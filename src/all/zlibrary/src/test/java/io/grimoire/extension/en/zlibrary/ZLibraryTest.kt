package io.grimoire.extension.en.zlibrary

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.pref.PrefValue
import io.grimoire.api.network.CloudflareException
import io.grimoire.api.network.SourceHttpPlatform
import io.grimoire.api.network.SourceNetwork
import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.UnknownHostException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZLibraryTest {
    private object Network : SourceHttpPlatform {
        override val cookieJar = CookieJar.NO_COOKIES
        override val userAgent = "test"
        lateinit var serve: (Request) -> Response
        override val interceptors = listOf(Interceptor { serve(it.request()) })
    }

    private val requests = mutableListOf<Request>()
    private val source = run {
        SourceNetwork.install(Network)
        ZLibrary()
    }

    private fun respond(block: Request.() -> Response) {
        Network.serve = {
            requests.add(it)
            it.block()
        }
    }

    private fun Request.reply(body: String, status: Int = 200, type: String = "text/html") =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .header("Content-Type", type).body(body.toResponseBody()).build()

    private val archive = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use {
            it.putNextEntry(ZipEntry("mimetype"))
            it.write("application/epub+zip".toByteArray())
        }
    }.toByteArray()

    private fun Request.file() = reply("", type = "application/octet-stream").newBuilder()
        .body(archive.toResponseBody()).build()

    @Test
    fun customOriginAndValidation() = runBlocking {
        source.setPreferences(mapOf("base_url" to PrefValue.Str("  http://mirror.test:8080/// ")))
        assertEquals("http://mirror.test:8080", source.baseUrl)
        respond { reply("<title>Welcome to nginx!</title>") }
        assertFalse(source.validateConfiguration().success)
        assertEquals("mirror.test", requests.single().url.host)
        for (invalid in listOf("file:///foo", "ftp://host", "https://user:pass@host/", "https://host/path")) {
            assertThrows(IllegalArgumentException::class.java) { source.setActiveHost(invalid) }
        }
        source.setPreferences(emptyMap())
        assertFalse(source.baseUrl.contains("mirror.test"))
    }

    @Test
    fun browserCheckStopsRotation() {
        respond { reply("<title>Checking your browser ...</title>", 503) }
        assertThrows(CloudflareException::class.java) { runBlocking { source.searchNovels("a", 1, emptyList()) } }
        assertEquals(1, requests.size)
    }

    private val novel = Novel("https://old.test/book/7/title", "Title", Language.EN)

    @Test
    fun cardsAndFailover() = runBlocking {
        source.setPreferences(mapOf("base_url" to PrefValue.Str("mirror.test")))
        respond {
            when (requests.size) {
                1 -> throw UnknownHostException()
                2 -> reply("unavailable", 500)
                3 -> reply("<title>Welcome to nginx!</title>")
                else -> reply("""
                    <z-bookcard href="//old.test/book/7/title?ref=1" extension="epub" language="English">
                    <span slot="title">Title</span><span slot="author">Author</span>
                    <img data-src="//images.test/c.jpg"></z-bookcard>
                    <div class="resItemBox"><h3><a href="/book/8/book">Book</a></h3>
                    <div class="format">File: EPUB, 1MB</div></div>
                    <z-bookcard href="/book/9" extension="pdf" title="PDF"></z-bookcard>
                """)
            }
        }
        val hits = source.searchNovels("Title", 2, emptyList())
        assertEquals(listOf("/book/7/title", "/book/8/book"), hits.map { it.url })
        assertEquals("Author", hits.first().author)
        assertEquals("https://images.test/c.jpg", hits.first().thumbnailUrl)
        assertNull(hits.last().author)
        assertEquals("2", requests.last().url.queryParameter("page"))
        assertEquals("mirror.test", requests.first().url.host)
        respond { reply("<meta property='og:title' content='Title | Author'>") }
        assertEquals(hits.first().url, source.getNovelDetails(novel).url)
        assertEquals(requests[3].url.host, requests[4].url.host)
        assertEquals("${source.activeHost}/login", source.loginUrl)
    }

    @Test
    fun shelfEndsAfterFirstPage() = runBlocking {
        respond { reply("""<a href="/book/7/title"><z-cover title="Book"></z-cover></a>""") }
        assertEquals("Book", source.getPopularNovels(1).single().title)
        assertTrue(source.getPopularNovels(2).isEmpty())
        assertEquals(1, requests.size)
    }

    @Test
    fun explicitDownloadLinksUseCurrentPage() = runBlocking {
        source.setActiveHost("http://mirror.test:8080")
        respond {
            when (url.encodedPath) {
                "/book/7/title" -> reply("""<a class="reader-link" href="/read/7">Read</a>
                    <a class="addDownloadedBook" href="file">Get</a>""")
                "/book/7/file" -> reply("<a download href='//cdn.test/book.epub'>Download</a>")
                else -> file()
            }
        }
        assertArrayEquals(archive, source.getEpub(novel))
        assertEquals("http://mirror.test:8080/book/7/file", requests[1].url.toString())
        assertEquals("http://cdn.test/book.epub", requests.last().url.toString())
    }

    @Test
    fun loginAndQuotaStopWithoutRetry() {
        for ((body, expected) in listOf("Please log in" to "Sign in", "Daily download limit reached" to "limit")) {
            requests.clear()
            respond {
                if (url.encodedPath == "/dl/7") reply("<html>$body</html>", type = "application/octet-stream")
                else reply("<a href='/dl/7'>Get</a>")
            }
            val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
            assertTrue(error.message!!.contains(expected))
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun rejectsCorruptFile() {
        respond {
            if (url.encodedPath == "/dl/7") reply("bad", type = "application/epub+zip")
            else reply("<a href='/dl/7'>Get</a>")
        }
        assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
    }

    @Test
    fun truncatedZipIsRejected() {
        respond {
            if (url.encodedPath == "/dl/7") file().newBuilder().body(archive.copyOf(40).toResponseBody()).build()
            else reply("<a href='/dl/7'>Get</a>")
        }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertTrue(error.message!!.contains("Incomplete EPUB"))
    }
}
