package io.grimoire.extension.en.zlibrary

import com.sun.net.httpserver.HttpServer
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.pref.PrefValue
import io.grimoire.api.network.CloudflareException
import io.grimoire.api.network.SourceBrowserCookies
import io.grimoire.api.network.SourceCookieStore
import io.grimoire.api.network.SourceHttpPlatform
import io.grimoire.api.network.SourceNetwork
import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZLibraryTest {
    private object Network : SourceHttpPlatform, SourceBrowserCookies {
        var cookieHeaderValue = "remix_userid=1; other_session=test"
        var cookieHost: String? = null
        val expired = mutableListOf<Pair<HttpUrl, String>>()
        override val cookies = object : SourceCookieStore {
            override fun cookieHeader(url: HttpUrl) =
                if (cookieHost == null || cookieHost == url.host) cookieHeaderValue else ""
            override fun setCookie(url: HttpUrl, header: String) {
                expired.add(url to header)
            }
            override fun flush() = Unit
        }
        override val cookieJar = CookieJar.NO_COOKIES
        override val userAgent = "test"
        lateinit var serve: (Interceptor.Chain) -> Response
        override val interceptors = listOf(Interceptor { serve(it) })
    }

    private val requests = mutableListOf<Request>()
    private val source = run {
        SourceNetwork.install(Network)
        ZLibrary()
    }

    private fun respond(block: Request.() -> Response) {
        Network.serve = {
            requests.add(it.request())
            it.request().block()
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

    @Test
    fun browserCheckAfterRedirectReportsFinalUrl() {
        source.setActiveHost("https://mirror-a.test")
        val finalUrl = "https://mirror-b.test/search?q=a"
        respond {
            newBuilder().url(finalUrl).build().reply("", 403).newBuilder()
                .header("cf-mitigated", "challenge").build()
        }

        val error = assertThrows(CloudflareException::class.java) {
            runBlocking { source.searchNovels("a", 1, emptyList()) }
        }
        assertEquals("mirror-a.test", requests.single().url.host)
        assertEquals(finalUrl, error.url)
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
        val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertEquals("Invalid EPUB. The mirror did not return a ZIP file.", error.message)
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

    private fun Request.redirectedTo(target: String, body: String) =
        reply(body).newBuilder()
            .request(newBuilder().url(url.resolve(target)!!).build())
            .priorResponse(reply("", 302).newBuilder().header("Location", target).body(null).build())
            .build()

    @Test
    fun htmlBaseResolvesLinksWithoutChangingTheBookLocation() = runBlocking {
        val query = "Assassin's Apprentice"
        respond {
            when (url.encodedPath) {
                "/s/Assassin's%20Apprentice" -> reply("""
                    <base href="/">
                    <z-bookcard href="book/7/title" extension="epub" title="$query"></z-bookcard>
                """)
                "/book/7/title" -> reply("""
                    <base href="/">
                    <h1>$query</h1><img class="cover" src="cover.jpg">
                    <a download href="file.epub">Download</a>
                """)
                "/file.epub" -> file()
                else -> error("Unexpected request: $url")
            }
        }
        val hit = source.searchNovels(query, 1, emptyList()).single()
        assertEquals("/book/7/title", hit.url)
        val details = source.getNovelDetails(hit)
        assertEquals(query, details.title)
        assertEquals("${source.baseUrl}/cover.jpg", details.thumbnailUrl)
        assertArrayEquals(archive, source.getEpub(details))
        assertEquals("${source.baseUrl}/book/7/title", requests.last().header("Referer"))
        assertEquals(4, requests.size)
    }

    private fun withLocalMirror(setup: HttpServer.() -> Unit, test: () -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.setup()
        server.start()
        val previous = Network.cookieHeaderValue
        try {
            source.setActiveHost("http://127.0.0.1:${server.address.port}")
            Network.serve = { chain ->
                val request = chain.request()
                requests.add(request)
                if (request.url.host != "127.0.0.1") throw UnknownHostException("offline")
                chain.proceed(request)
            }
            test()
        } finally {
            Network.cookieHeaderValue = previous
            server.stop(0)
        }
    }

    @Test
    fun homepageRedirectPromptsSignInEvenWithStaleCookies() = withLocalMirror({
        createContext("/book/") { exchange ->
            exchange.responseHeaders.add("Location", "/")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        createContext("/") { exchange ->
            val html = """<base href="/book/7/title"><h1>Welcome</h1>""".toByteArray()
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
    }) {
        for (cookies in listOf("", "remix_userid=7; remix_userkey=expired")) {
            Network.cookieHeaderValue = cookies
            val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
            assertEquals("ActionRequired", error.javaClass.simpleName)
            val message = error.message.orEmpty()
            assertTrue(message.contains("Sign in to Z-Library"), message)
            assertTrue(message.contains("HTTP 302"), message)
            assertTrue(message.contains("127.0.0.1 (/)"), message)
            assertEquals(source.hosts.size, error.suppressed.size)
        }
    }

    @Test
    fun diamwallSearchRedirectStopsAtFirstResponse() {
        val hits = java.util.concurrent.atomic.AtomicInteger()
        withLocalMirror({
            createContext("/s/") { exchange ->
                hits.incrementAndGet()
                exchange.responseHeaders.add("Location", exchange.requestURI.toString())
                exchange.responseHeaders.add("Set-Cookie", "__diamwall=challenge; Path=/")
                exchange.sendResponseHeaders(307, -1)
                exchange.close()
            }
        }) {
            val error = assertThrows(CloudflareException::class.java) {
                runBlocking { source.searchNovels("Assassin's Apprentice", 1, emptyList()) }
            }
            assertEquals(requests.single().url.toString(), error.url)
            assertEquals(1, hits.get())
        }
    }

    @Test
    fun homepageOrParkedMirrorFailsOverToAWorkingMirror() = runBlocking {
        val home = "<title>Z-Library – world's largest e-book library</title><h1>Other</h1>"
        for (first in listOf<Request.() -> Response>(
            { redirectedTo("/", "<h1>Welcome</h1>") },
            { redirectedTo("https://ww38.parked.test/", "<h1>Parked</h1>") },
            { reply(home) },
        )) {
            val start = ZLibrary()
            requests.clear()
            respond { if (requests.size == 1) first() else reply("<h1>Title</h1>") }
            assertEquals("Title", start.getNovelDetails(novel).title)
            assertEquals(2, requests.size)
            assertEquals(requests.last().url.resolve("/").toString().trimEnd('/'), start.activeHost)
        }
    }

    @Test
    fun everyMirrorRedirectingHomeWithStaleCookiesPromptsSignIn() {
        respond { redirectedTo("/", "<h1>Welcome</h1>") }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertEquals("ActionRequired", error.javaClass.simpleName)
        assertTrue(error.message!!.contains("HTTP 302: z-lib.gd redirected to z-lib.gd (/)"))
        assertEquals(source.hosts.size, requests.size)
    }

    @Test
    fun homepageWithoutRedirectKeepsMirrorHintWhenOnlyActiveHostHasCookies() {
        Network.cookieHost = "z-lib.gd"
        try {
            respond { reply("<title>Z-Library – world's largest e-book library</title>") }
            val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
            assertTrue(error.message!!.startsWith("Book redirected away from "))
            assertTrue(error.message!!.contains("working mirror"))
            assertEquals(source.hosts.size, requests.size)
        } finally {
            Network.cookieHost = null
        }
    }

    @Test
    fun everyMirrorRedirectingToParkedPageReportsMirrorHint() {
        respond { redirectedTo("https://parked.test/", "<h1>Welcome</h1>") }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertTrue(error.message!!.startsWith("Book redirected away from "))
        assertTrue(error.message!!.contains("Sign in to Z-Library in the source browser"))
        assertEquals(source.hosts.size, requests.size)
    }

    @Test
    fun canonicalEditionAndOtherMirrorBookPagesAreAccepted() = runBlocking {
        for (target in listOf("/book/8/def/canonical.html", "https://other-mirror.test/book/7/abc/title.html")) {
            requests.clear()
            respond { redirectedTo(target, "<h1>Title</h1>") }
            val details = source.getNovelDetails(novel)
            assertEquals("Title", details.title)
            assertEquals("/book/7/title", details.url)
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun singleLoginRedirectStopsRotation() {
        respond { redirectedTo("https://singlelogin.test/?from=mirror", "<h1>Sign in</h1>") }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
        assertEquals("Sign in to Z-Library using the source browser.", error.message)
        assertEquals(1, requests.size)
    }

    @Test
    fun legacyBookKeysAreRequestedOnTheActiveMirror() = runBlocking {
        respond { reply("<h1>Title</h1>") }
        for (key in listOf("https://z-library.old/book/7/abc/title.html?dsource=recommend", "/book/7", "book/7/abc")) {
            requests.clear()
            assertEquals("Title", source.getNovelDetails(novel.copy(url = key)).title)
            val path = requests.single().url.encodedPath
            assertTrue(path.startsWith("/book/7"), path)
            assertEquals(source.activeHost, requests.single().url.resolve("/").toString().trimEnd('/'))
        }
    }

    @Test
    fun failedFallbackNeverBecomesActive() {
        val initial = source.activeHost
        for (status in listOf(401, 503)) {
            requests.clear()
            respond {
                if (requests.size == 1) reply("<h1>Book with no file</h1>")
                else reply(if (status == 503) "<title>Checking your browser</title>" else "", status)
            }
            val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
            if (status == 503) assertTrue(error is CloudflareException) else assertTrue(error.message!!.contains("Sign in"))
            assertEquals(2, requests.size)
            assertEquals(initial, source.activeHost)
            respond { reply("<h1>Title</h1>") }
            runBlocking { source.getNovelDetails(novel) }
            assertEquals("$initial/book/7/title", requests.last().url.toString())
        }
    }

    @Test
    fun scriptedButtonRequiresBrowserUnlessDirectLinkExists() {
        val button = """<a class="addDownloadedBook" href="/dl/placeholder">Download</a>
            <script>document.querySelector('.addDownloadedBook')</script>"""
        respond { reply(button) }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertTrue(error.message!!.contains("requires the website"))
        assertEquals(1, requests.size)
        respond {
            when (url.encodedPath) {
                "/book/7/title" -> reply(button + "<a download href='/dl/7'>EPUB</a>")
                "/dl/7" -> reply("""<meta http-equiv="refresh" content="0; url='/file.epub'">""")
                "/file.epub" -> file()
                else -> error("Unexpected download path")
            }
        }
        assertArrayEquals(archive, runBlocking { source.getEpub(novel) })
        assertEquals(4, requests.size)
    }

    @Test
    fun noContentAndNonEpubAreTerminal() {
        respond {
            if (url.encodedPath == "/dl/7") reply("", 204)
            else reply("<a href='/dl/7'>Get</a>")
        }
        val refused = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertTrue(refused.message!!.contains("HTTP 204"))
        assertEquals(2, requests.size)
        requests.clear()
        respond { reply("<div class='property_file'><span class='property_value'>PDF</span></div>") }
        val unavailable = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertTrue(unavailable.message!!.contains("EPUB unavailable"))
        assertEquals(1, requests.size)
    }

    @Test
    fun downloadChainsStopOnRepeatOrAfterFourHopsPerMirror() {
        for (loop in listOf(true, false)) {
            requests.clear()
            respond {
                val number = if (loop) 1 else requests.size
                reply("<a href='/dl/$number'>Next</a>")
            }
            val error = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
            val reason = if (loop) "Repeated Z-Library download link" else "Too many Z-Library download redirects"
            assertTrue(error.message!!.contains(reason))
            assertEquals(source.hosts.size * (if (loop) 2 else 5), requests.size)
        }
    }

    @Test
    fun logoutClearsDedicatedSessionsAndLimitsCustomCookieScope() = runBlocking {
        Network.expired.clear()
        assertNull(source.loginSuccessUrl)
        source.logout()
        assertTrue(Network.expired.any { it.second.startsWith("other_session=;") })
        Network.expired.clear()
        source.setActiveHost("https://sub.mirror.test")
        source.logout()
        assertTrue(Network.expired.isNotEmpty())
        for ((url, header) in Network.expired) {
            assertEquals("sub.mirror.test", url.host)
            assertTrue(header.startsWith("remix_userid=;"))
            assertTrue("Max-Age=0" in header)
            assertFalse("Domain=.mirror.test" in header || "Domain=mirror.test" in header)
        }
    }

    @Test
    fun emptySearchStopsButMaintenanceRotates() = runBlocking {
        for (empty in listOf("<p>No results</p>", "<div class='no-results'></div>", "<p>Nothing found</p>")) {
            requests.clear()
            respond { reply(empty) }
            assertTrue(source.searchNovels("unknown", 1, emptyList()).isEmpty())
            assertEquals(1, requests.size)
        }
        requests.clear()
        respond {
            if (requests.size == 1) reply("<html><body>Maintenance</body></html>")
            else reply("""<z-bookcard href="/book/7/title" extension="epub" title="Title"></z-bookcard>""")
        }
        assertEquals("/book/7/title", source.searchNovels("Title", 1, emptyList()).single().url)
        assertEquals(2, requests.size)
        assertNotEquals(requests.first().url.host, requests.last().url.host)
    }

    @Test
    fun loginRedirectAndRateLimitStopRotation() {
        respond { reply("").newBuilder().request(newBuilder().url(url.resolve("/login")!!).build()).build() }
        val login = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
        assertTrue(login.message!!.contains("Sign in"))
        assertEquals(1, requests.size)
        requests.clear()
        respond {
            if (url.encodedPath == "/dl/7") reply("", 429)
            else reply("<a href='/dl/7'>Get</a>")
        }
        val limit = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertTrue(limit.message!!.contains("rate limit"))
        assertEquals(2, requests.size)
    }

    @Test
    fun contentErrorSurvivesLaterOutagesAndOnlyTransportFailuresSuggestSettings() {
        respond {
            if (requests.size == 1) reply("<h1>Book</h1>") else throw UnknownHostException()
        }
        val missing = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertEquals("No EPUB link. Sign in or choose an EPUB edition.", missing.message)
        assertEquals(source.hosts.size, requests.size)
        requests.clear()
        respond { reply("Unavailable", 502) }
        val outage = assertThrows(IOException::class.java) { runBlocking { source.getEpub(novel) } }
        assertTrue(outage.message!!.contains("mirrors unavailable. Check Source Settings. HTTP 502"))
        assertEquals(source.hosts.size, requests.size)
    }

    @Test
    fun missingShelfFailsValidationAndRetriesPopularAcrossMirrors() {
        respond { reply("<html><body>Home</body></html>") }
        assertFalse(runBlocking { source.validateConfiguration() }.success)
        assertEquals(1, requests.size)
        requests.clear()
        val error = assertThrows(IOException::class.java) { runBlocking { source.getPopularNovels(1) } }
        assertEquals("No Z-Library shelf found.", error.message)
        assertEquals(source.hosts.map { "$it/" }, requests.map { it.url.toString() })
    }

    @Test
    fun epubCardsWithUnusableBookLinksDoNotCountAsEmptyResults() {
        respond { reply("""<z-bookcard extension="epub" href="/reader/7" title="Title"></z-bookcard>""") }
        val error = assertThrows(IOException::class.java) { runBlocking { source.searchNovels("Title", 1, emptyList()) } }
        assertEquals("Missing Z-Library book links.", error.message)
        assertEquals(source.hosts.map { "$it/" }, requests.map { it.url.resolve("/").toString() })
    }

    @Test
    fun broadenedLoginRedirectsStopWithoutRotating() {
        for (target in listOf(
            "/signin",
            "/sign-in",
            "/auth",
            "/users/login",
            "/en/login",
            "/?redirect=/book/7/title",
        )) {
            requests.clear()
            respond { redirectedTo(target, "<h1>Sign in</h1>") }
            val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
            assertEquals("Sign in to Z-Library using the source browser.", error.message, "target=$target")
            assertEquals(1, requests.size, "target=$target")
        }
    }

    @Test
    fun unauthenticatedHomepageRedirectFailsOverThenPromptsSignIn() {
        Network.cookieHeaderValue = ""
        try {
            respond { redirectedTo("/", "<title>Z-Library – world's largest e-book library</title>") }
            val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
            assertEquals(
                "Sign in to Z-Library using the source browser. HTTP 302: z-lib.gd redirected to z-lib.gd (/).",
                error.message,
            )
            assertEquals(source.hosts.size, requests.size)
            requests.clear()
            respond { reply("<title>Z-Library – world's largest e-book library</title>") }
            val home = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
            assertEquals("Sign in to Z-Library using the source browser.", home.message)
            assertEquals(source.hosts.size, requests.size)
        } finally {
            Network.cookieHeaderValue = "remix_userid=1; other_session=test"
        }
    }

    @Test
    fun unexpectedRedirectReportsRequestedAndFinalHostPlusFallbackOutages() {
        respond {
            when (requests.size) {
                1 -> redirectedTo("https://other-mirror.test/welcome", "<h1>Welcome</h1>")
                2 -> reply("Unavailable", 503)
                else -> throw UnknownHostException("z-library.ec down")
            }
        }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
        val message = error.message!!
        assertTrue(message.contains("z-lib.gd redirected to other-mirror.test (/welcome)"), message)
        assertTrue(message.contains("Fallback mirrors unavailable:"), message)
        assertTrue(message.contains("z-lib.gl: HTTP 503"), message)
        assertTrue(message.contains("z-library.ec: z-library.ec down"), message)
        assertEquals(source.hosts.size, requests.size)
    }

    @Test
    fun diamwallHttp517TriggersCloudflareExceptionWithoutRotation() {
        respond {
            reply("", 517).newBuilder()
                .header("Set-Cookie", "__diamwall=0xdeadbeef; Path=/; Secure; SameSite=None")
                .build()
        }
        val error = assertThrows(CloudflareException::class.java) {
            runBlocking { source.getNovelDetails(novel) }
        }
        assertTrue(error.url.endsWith("/book/7/title"))
        assertEquals(1, requests.size)
    }
}
