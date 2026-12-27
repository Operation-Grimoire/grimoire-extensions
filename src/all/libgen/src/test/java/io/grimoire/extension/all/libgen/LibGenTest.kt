package io.grimoire.extension.all.libgen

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

class LibGenTest {
    private object Network : SourceHttpPlatform {
        override val cookieJar = CookieJar.NO_COOKIES
        override val userAgent = "test"
        lateinit var serve: (Request) -> Response
        override val interceptors = listOf(Interceptor { serve(it.request()) })
    }

    private val requests = mutableListOf<Request>()
    private val source = run {
        SourceNetwork.install(Network)
        LibGen()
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

    private val md5 = "a".repeat(32)
    private val path = "/edition.php?id=7&md5=$md5"
    private val novel = Novel("https://old.test$path", "Book", Language.EN)

    @Test
    fun tableAndFailover() = runBlocking {
        respond {
            when (requests.size) {
                1 -> throw UnknownHostException()
                2 -> reply("unavailable", 502)
                3 -> reply("<title>This domain has been seized</title>")
                else -> reply("""
                    <table><tr><td><img data-src="//images.test/c.jpg"></td>
                    <td><a href="edition.php?id=7">Book</a></td><td>Author</td><td></td><td></td>
                    <td>English</td><td></td><td></td><td>epub</td>
                    <td><a href="/ads.php?md5=$md5">1</a></td></tr></table>
                """)
            }
        }
        val item = source.searchNovels("Book", 2, emptyList()).single()
        assertEquals(path, item.url)
        assertEquals("Author", item.author)
        assertEquals("https://images.test/c.jpg", item.thumbnailUrl)
        assertEquals("2", requests.last().url.queryParameter("page"))
        assertEquals(4, requests.size)
        respond { reply("<p><strong>Title:</strong> Book</p>") }
        assertEquals(path, source.getNovelDetails(novel).url)
        assertEquals(requests[3].url.host, requests[4].url.host)
        assertEquals("/edition.php", requests.last().url.encodedPath)
    }

    @Test
    fun cardAndFileJson() = runBlocking {
        respond { reply("""<div class="book-card" data-extension="epub" data-md5="$md5"
            data-edition-id="7"><h3>Book</h3></div>""") }
        assertEquals(path, source.searchNovels("Book", 1, emptyList()).single().url)
        respond { reply("""<script type="application/json">
            {"123":{"extension":"epub","locator":"Book.epub","md5":"$md5","editions":{"8":{"e_id":"7"}}}}
            </script>""") }
        assertEquals(path, source.searchNovels("Book", 1, emptyList()).single().url)
        respond { reply("""<a href="?curtab=f">Files <span class="badge">0</span></a>""") }
        assertTrue(source.searchNovels("nothing", 1, emptyList()).isEmpty())
        assertEquals(3, requests.size)
    }

    @Test
    fun restartsKeyedDownloadOnNewHost() = runBlocking {
        respond {
            when (url.encodedPath) {
                "/ads.php" -> reply("""<a href="get.php?key=${url.host}">GET</a>""")
                else -> {
                    assertEquals(url.host, url.queryParameter("key"))
                    assertTrue(header("Referer")!!.contains("/ads.php"))
                    if (requests.size == 2) reply("<html>error</html>", type = "application/epub+zip") else file()
                }
            }
        }
        assertArrayEquals(archive, source.getEpub(novel))
        assertEquals(4, requests.size)
        assertNotEquals(requests[0].url.host, requests[2].url.host)
    }

    @Test
    fun corruptDownloadFails() {
        respond {
            if (url.encodedPath == "/ads.php") reply("<a href='/get.php'>GET</a>")
            else reply("broken", type = "application/octet-stream")
        }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertEquals("Invalid EPUB. The mirror did not return a ZIP file.", error.message)
    }

    @Test
    fun recoverMissingHashFromEditionFileRow() = runBlocking {
        respond { reply("""
            <p><strong>Title:</strong> Book</p>
            <table id="tablelibgen"><tr><td><strong>Extension:</strong> epub<br>
            <a href="ads.php?md5=$md5">1</a></td></tr></table>
        """) }
        assertEquals(path, source.getNovelDetails(novel.copy(url = "/edition.php?id=7")).url)
    }

    @Test
    fun eachLanguageStartsOnItsFirstPage() = runBlocking {
        source.setEnabledLanguages(setOf(Language.EN, Language.FR))
        respond { reply("<p>No results</p>") }
        for (page in 1..3) source.searchNovels("Book", page, emptyList())
        assertEquals(listOf(null, null, "2"), requests.map { it.url.queryParameter("page") })
        assertEquals(listOf("eng", "fre", "eng"), requests.map { it.url.queryParameter("req")!!.substringAfter("lang:") })
    }

    @Test
    fun unrecognizedPageRotatesButPdfOnlyResultsDoNot() = runBlocking {
        fun table(format: String) = """<table><tr><td><a href="edition.php?id=7">Book</a></td>
            <td>$format</td><td><a href="ads.php?md5=$md5">GET</a></td></tr></table>"""
        respond { reply(if (requests.size == 1) "<html><body>Maintenance</body></html>" else table("epub")) }
        assertEquals(path, source.searchNovels("Book", 1, emptyList()).single().url)
        assertEquals(2, requests.size)
        assertNotEquals(requests.first().url.host, requests.last().url.host)
        requests.clear()
        respond { reply(table("pdf")) }
        assertTrue(source.searchNovels("Book", 1, emptyList()).isEmpty())
        assertEquals(1, requests.size)
    }

    @Test
    fun fastestMirrorIsFirstAndUsesLighterSearch() = runBlocking {
        assertEquals("https://libgen.bz", source.baseUrl)
        assertEquals(
            listOf(
                "https://libgen.bz",
                "https://libgen.la",
                "https://libgen.li",
                "https://libgen.gl",
                "https://libgen.vg",
            ),
            source.hosts,
        )
        respond { reply("<p>No results</p>") }
        source.searchNovels("Witcher", 2, emptyList())
        assertEquals("25", requests.single().url.queryParameter("res"))
        assertEquals("2", requests.single().url.queryParameter("page"))
        assertEquals("on", requests.single().url.queryParameter("covers"))

        requests.clear()
        respond {
            reply("""
                <table><tr><th>Header</th></tr>
                <tr><td><a href="edition.php?id=7">Book</a></td><td>epub</td>
                <td><a href="ads.php?md5=$md5">1</a></td></tr></table>
            """)
        }
        assertTrue(source.validateConfiguration().success)
        assertEquals("25", requests.single().url.queryParameter("res"))
        assertNull(requests.single().url.queryParameter("covers"))
    }

    @Test
    fun filtersEditionCoversPlaceholderAndSupportsLazyDetailCovers() = runBlocking {
        respond {
            reply("""
                <table>
                  <tr><th>Title</th><th>Format</th></tr>
                  <tr>
                    <td><img src="/editioncovers/placeholder.jpg"></td>
                    <td><a href="edition.php?id=7">No Cover Book</a></td>
                    <td>epub</td>
                    <td><a href="ads.php?md5=$md5">1</a></td>
                  </tr>
                  <tr>
                    <td>
                      <img data-src="/editioncovers/bad.jpg" src="/covers/real.jpg">
                    </td>
                    <td><a href="edition.php?id=8">Real Cover Book</a></td>
                    <td>epub</td>
                    <td><a href="ads.php?md5=${"b".repeat(32)}">1</a></td>
                  </tr>
                </table>
            """)
        }
        val items = source.searchNovels("Book", 1, emptyList())
        assertEquals(2, items.size)
        assertNull(items[0].thumbnailUrl)
        assertEquals("${source.activeHost}/covers/real.jpg", items[1].thumbnailUrl)

        for ((attr, coverPath) in listOf(
            "data-src" to "/covers/lazy-src.jpg",
            "data-original" to "/fictioncovers/lazy-orig.jpg",
            "data-flickity-lazyload" to "/covers/flickity.jpg",
        )) {
            respond {
                reply("""
                    <p><strong>Title:</strong> Book</p>
                    <img src="/editioncovers/0byte.jpg">
                    <img $attr="$coverPath">
                """)
            }
            val details = source.getNovelDetails(novel)
            assertEquals("${source.activeHost}$coverPath", details.thumbnailUrl)
        }
    }
}
