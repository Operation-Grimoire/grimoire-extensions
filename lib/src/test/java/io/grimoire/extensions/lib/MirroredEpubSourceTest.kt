package io.grimoire.extensions.lib

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.UnknownHostException

class MirroredEpubSourceTest {
    private object Network : SourceHttpPlatform {
        override val cookieJar = CookieJar.NO_COOKIES
        override val userAgent = "test"
        lateinit var serve: (Request) -> Response
        override val interceptors = listOf(Interceptor { serve(it.request()) })
    }

    private class TestMirroredSource(
        defaults: List<String>,
        clock: () -> Long,
    ) : MirroredEpubSource(defaults, clock) {
        override val name = "TestSource"
        override val lang = Language.EN

        override fun checkMirror(host: String) {
            fetch("$host/check").close()
        }

        override suspend fun getNovelDetails(novel: Novel): Novel = error("unused")
        override suspend fun getEpub(novel: Novel): ByteArray = error("unused")

        suspend fun runOp(block: (String) -> String): String = onMirror(block)
        fun fetchUrl(url: String): Response = fetch(url)
        fun contentError(message: String, mirrorLevel: Boolean = false) = ContentFailure(message, mirrorLevel)
        fun actionError(message: String) = ActionRequired(message)
        fun rawClient() = client
    }

    private fun newSource(
        defaults: List<String> = listOf("https://a.test", "https://b.test", "https://c.test"),
        clock: () -> Long = { 0L },
    ): TestMirroredSource {
        SourceNetwork.install(Network)
        return TestMirroredSource(defaults, clock)
    }

    private fun Request.reply(
        body: String,
        status: Int = 200,
        type: String = "text/html",
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(this)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("fixture")
        .header("Content-Type", type)
        .apply { headers.forEach { (k, v) -> header(k, v) } }
        .body(body.toResponseBody())
        .build()

    @Test
    fun failedMirrorCoolsDownFor90SecondsAndRecoversAfterExpiry() = runBlocking {
        var now = 1_000L
        val source = newSource(clock = { now })
        val calls = mutableListOf<String>()

        val first = source.runOp { host ->
            calls += host
            if (host == "https://a.test") throw UnknownHostException("dns failed")
            host
        }
        assertEquals("https://b.test", first)
        assertEquals(listOf("https://a.test", "https://b.test"), calls)

        // Switching active host back to a.test still keeps it cooled behind healthy mirrors.
        source.setActiveHost("https://a.test")
        calls.clear()
        now += MirroredEpubSource.MIRROR_COOLDOWN_MS - 1
        val second = source.runOp { host ->
            calls += host
            if (host == "https://b.test" || host == "https://c.test") throw IOException("temporary")
            host
        }
        assertEquals("https://a.test", second)
        assertEquals(listOf("https://b.test", "https://c.test", "https://a.test"), calls)

        // Put a.test into cooldown again, then advance past 90s and verify it is tried first.
        calls.clear()
        source.runOp { host ->
            calls += host
            if (host == "https://a.test") throw IOException("offline")
            host
        }
        assertEquals(listOf("https://a.test", "https://b.test"), calls)

        source.setActiveHost("https://a.test")
        calls.clear()
        now += MirroredEpubSource.MIRROR_COOLDOWN_MS
        val recovered = source.runOp { host ->
            calls += host
            host
        }
        assertEquals("https://a.test", recovered)
        assertEquals(listOf("https://a.test"), calls)
    }

    @Test
    fun cloudflareActionRequiredAndContentFailureDoNotCoolMirror() = runBlocking {
        var now = 10_000L
        val source = newSource(clock = { now })

        // Non-retryable exceptions stop at a.test and never cool it.
        for (err in listOf(
            CloudflareException("https://a.test", "verify"),
            source.actionError("sign in"),
        )) {
            source.setActiveHost("https://a.test")
            val attempted = mutableListOf<String>()
            assertThrows(IOException::class.java) {
                runBlocking {
                    source.runOp { host ->
                        attempted += host
                        throw err
                    }
                }
            }
            assertEquals(listOf("https://a.test"), attempted)

            val calls = mutableListOf<String>()
            source.setActiveHost("https://a.test")
            val result = source.runOp { host ->
                calls += host
                host
            }
            assertEquals("https://a.test", result)
            assertEquals(listOf("https://a.test"), calls)
        }

        // ContentFailure rotates to healthy b.test (leaving b.test uncooled) and must NOT cool a.test.
        source.setActiveHost("https://a.test")
        val attempted = mutableListOf<String>()
        val fallbackResult = source.runOp { host ->
            attempted += host
            if (host == "https://a.test") throw source.contentError("missing file")
            host
        }
        assertEquals("https://b.test", fallbackResult)
        assertEquals(listOf("https://a.test", "https://b.test"), attempted)

        val calls = mutableListOf<String>()
        source.setActiveHost("https://a.test")
        val nextResult = source.runOp { host ->
            calls += host
            host
        }
        assertEquals("https://a.test", nextResult)
        assertEquals(listOf("https://a.test"), calls)
    }

    @Test
    fun mirrorClientUsesTighterConnectTimeoutAndSharesConnectionPool() {
        val source = newSource()
        assertEquals(10_000, source.mirrorClient.connectTimeoutMillis)
        assertEquals(30_000, source.mirrorClient.readTimeoutMillis)
        assertSame(source.rawClient().connectionPool, source.mirrorClient.connectionPool)
    }

    @Test
    fun http517AndDiamwallCookieTriggerCloudflareException() {
        val source = newSource()

        // Bare HTTP 517 without body marker or Set-Cookie.
        Network.serve = { it.reply("", status = 517) }
        val status517 = assertThrows(CloudflareException::class.java) {
            source.fetchUrl("https://a.test/book/1")
        }
        assertEquals("https://a.test/book/1", status517.url)

        // Non-success response carrying non-empty __diamwall cookie (case-insensitive).
        Network.serve = {
            it.reply(
                "<html><body>gate</body></html>",
                status = 403,
                headers = mapOf("Set-Cookie" to "__DiamWall=0xabc123; Path=/; Secure; SameSite=None"),
            )
        }
        val cookieGate = assertThrows(CloudflareException::class.java) {
            source.fetchUrl("https://a.test/book/2")
        }
        assertEquals("https://a.test/book/2", cookieGate.url)

        // HTTP 200 carrying __diamwall cookie with a diamwall body marker still challenges.
        Network.serve = {
            it.reply(
                "<html><body>diamwall check</body></html>",
                status = 200,
                headers = mapOf("Set-Cookie" to "__diamwall=0xabc123; Path=/; Secure; SameSite=None"),
            )
        }
        val bodyGate = assertThrows(CloudflareException::class.java) {
            source.fetchUrl("https://a.test/book/3")
        }
        assertEquals("https://a.test/book/3", bodyGate.url)

        // Successful 200 book page or EPUB refreshing __diamwall must NOT be rejected.
        Network.serve = {
            it.reply(
                "<html><body><h1>Book</h1></body></html>",
                status = 200,
                headers = mapOf("Set-Cookie" to "__diamwall=0xabc123; Path=/; Secure; SameSite=None"),
            )
        }
        source.fetchUrl("https://a.test/book/4").use { assertEquals(200, it.code) }

        Network.serve = {
            it.reply(
                "PK\u0003\u0004epub",
                status = 200,
                type = "application/epub+zip",
                headers = mapOf("Set-Cookie" to "__diamwall=0xabc123; Path=/; Secure; SameSite=None"),
            )
        }
        source.fetchUrl("https://a.test/book/5").use { assertEquals(200, it.code) }

        // Clearing cookie (__diamwall=;) on non-success must not be treated as a challenge.
        Network.serve = {
            it.reply(
                "<html><body>forbidden</body></html>",
                status = 403,
                headers = mapOf("Set-Cookie" to "__diamwall=; Max-Age=0; Path=/"),
            )
        }
        val regularHttp = assertThrows(IOException::class.java) {
            source.fetchUrl("https://a.test/book/6")
        }
        assertTrue(regularHttp !is CloudflareException)
        assertEquals("HTTP 403 from a.test", regularHttp.message)
    }

    @Test
    fun onMirrorReportsFallbackOutagesAndPrefersBookSpecificErrors() {
        val source = newSource()

        // Mirror-level failure + fallback outages includes outage summary.
        val mirrorErr = assertThrows(IOException::class.java) {
            runBlocking {
                source.runOp { host ->
                    when (host) {
                        "https://a.test" -> throw source.contentError("Book redirected away.", mirrorLevel = true)
                        "https://b.test" -> throw IOException("HTTP 503 from b.test")
                        else -> throw UnknownHostException("c.test unresolved")
                    }
                }
            }
        }
        assertTrue(mirrorErr.message!!.contains("Book redirected away."))
        assertTrue(mirrorErr.message!!.contains("Fallback mirrors unavailable:"))
        assertTrue(mirrorErr.message!!.contains("b.test: HTTP 503 from b.test"))
        assertTrue(mirrorErr.message!!.contains("c.test: c.test unresolved"))
        assertEquals(2, mirrorErr.suppressed.size)

        // Book-specific error keeps clean message and preserves fallback outages as suppressed.
        val bookErr = assertThrows(IOException::class.java) {
            runBlocking {
                source.runOp { host ->
                    when (host) {
                        "https://a.test" -> throw source.contentError("No EPUB link.")
                        else -> throw IOException("HTTP 502 from b.test")
                    }
                }
            }
        }
        assertEquals("No EPUB link.", bookErr.message)
        assertEquals(2, bookErr.suppressed.size)

        // Mirror-level error on mirror #1 yields to book-specific error on mirror #2.
        val preferred = assertThrows(IOException::class.java) {
            runBlocking {
                source.runOp { host ->
                    when (host) {
                        "https://a.test" -> throw source.contentError("Unrecognized page.", mirrorLevel = true)
                        "https://b.test" -> throw source.contentError("Invalid EPUB.")
                        else -> throw IOException("HTTP 503 from c.test")
                    }
                }
            }
        }
        assertEquals("Invalid EPUB.", preferred.message)
    }
}
