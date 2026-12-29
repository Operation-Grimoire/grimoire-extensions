package io.grimoire.extension.en.novelbuddy

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.IOException

class NovelBuddyTest {
    private val novel = Novel("/fixture-book", "Browse title", Language.EN)
    private val title = """{"id":"fixture-id","slug":"fixture-book","name":"Fixture Book","cv":123,"authors":[{"name":"Writer"}],"genres":[{"name":"Fantasy"}],"summary":"<p>A <b>story</b>.</p>","status":"Completed","rating":4.5}"""
    private val failedPage = page("null", "\"The request took too long to load. Please try again.\"")
    private fun page(manga: String, error: String = "null") = """<script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"initialManga":$manga,"initialError":$error}}}</script>"""
    private fun source(requests: MutableList<String>, respond: (String) -> Pair<Int, String>) = object : NovelBuddy() {
        override val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath + (chain.request().url.encodedQuery?.let { "?$it" } ?: "")
            requests += chain.request().url.host + path
            val (status, body) = respond(path)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()
    }

    // Reduced from the 29 Dec 2026 title page, chapter list and reader responses.
    private val shadowPath = "/titles/VYPGVZ8z-shadow-slave"
    private val firstPath = "$shadowPath/DoQwZ1K8-chapter-1-nightmare-begins"
    private val shadow = """{"id":"VYPGVZ8z","url":"$shadowPath","slug":"shadow-slave","name":"Shadow Slave","cv":1798526126241}"""
    private val first = """{"id":"DoQwZ1K8","url":"$firstPath","slug":"chapter-1-nightmare-begins","name":"Chapter 1: Nightmare Begins","number":1}"""
    private val last = """{"id":"Dxw74v3Y","url":"$shadowPath/Dxw74v3Y-chapter-3282-gift-of-life","slug":"chapter-3282-gift-of-life","name":"Chapter 3282 Gift of Life","number":3282}"""

    @Test fun `browse search details and saved paths use the same title and chapter keys`() = runBlocking {
        val old = "/shadow-slave"
        val oldFirst = "$old/chapter-1-nightmare-begins"
        val source = source(mutableListOf()) { path ->
            200 to when (path) {
                "/popular?page=1", "/latest?page=1" ->
                    """<script id="__NEXT_DATA__">{"props":{"pageProps":{"items":[$shadow]}}}</script>"""
                "/titles/search?q=Shadow&page=1&limit=24" -> """{"data":{"items":[$shadow]}}"""
                old, shadowPath -> page(shadow)
                "/titles/VYPGVZ8z/chapters?cv=1798526126241" -> """{"data":{"chapters":[$last,$first]}}"""
                oldFirst, firstPath ->
                    """<script id="__NEXT_DATA__">{"props":{"pageProps":{"initialChapter":{"content":"<p>Text</p>"}}}}</script>"""
                else -> error("Unexpected request $path")
            }
        }
        val popular = source.getPopularNovels(1).single()
        assertEquals(old, popular.url)
        assertEquals(old, source.getLatestUpdates(1).single().url)
        assertEquals(old, source.searchNovels("Shadow", 1, emptyList()).single().url)
        for (path in listOf(old, "https://novelbuddy.me$old", shadowPath)) {
            val saved = popular.copy(url = path)
            assertEquals(old, source.getNovelDetails(saved).url)
            val chapters = source.getChapterList(saved)
            assertEquals(listOf(oldFirst, "$old/chapter-3282-gift-of-life"), chapters.map { it.url })
            assertEquals(listOf(1f, 3282f), chapters.map { it.chapterNumber })
            assertEquals("Chapter 1: Nightmare Begins", chapters.first().name)
            for (url in listOf(oldFirst, firstPath)) {
                assertEquals(1, source.getPageList(chapters.first().copy(url = url)).size)
            }
        }
    }

    @Test fun `an ID path with a timed out page still looks up the plain slug`() = runBlocking {
        val source = source(mutableListOf()) { path ->
            200 to when (path) {
                shadowPath -> failedPage
                "/titles/by-slug/shadow-slave?include=details" -> """{"success":true,"data":{"title":$shadow}}"""
                else -> error("Unexpected request $path")
            }
        }
        assertEquals("/shadow-slave", source.getNovelDetails(novel.copy(url = shadowPath)).url)
    }

    @Test fun `titles without a legacy slug keep the supplied paths`() = runBlocking {
        val onlyId = """{"id":"VYPGVZ8z","url":"$shadowPath","name":"Shadow Slave"}"""
        val source = source(mutableListOf()) { path ->
            200 to when (path) {
                "/titles/search?q=Shadow&page=1&limit=24" -> """{"data":{"items":[$onlyId]}}"""
                shadowPath -> page(onlyId)
                "/titles/VYPGVZ8z/chapters?cv=" -> """{"data":{"chapters":[$first]}}"""
                else -> error("Unexpected request $path")
            }
        }
        val book = source.searchNovels("Shadow", 1, emptyList()).single()
        assertEquals(shadowPath, book.url)
        val details = source.getNovelDetails(book)
        assertEquals(shadowPath, details.url)
        assertEquals(firstPath, source.getChapterList(details).single().url)
    }

    @Test fun `ambiguous and missing chapter slugs keep distinct API paths`() = runBlocking {
        val other = first.replace("DoQwZ1K8", "OtherId")
        val noSlug = """{"id":"NoSlug","url":"$shadowPath/NoSlug","number":2}"""
        val source = source(mutableListOf()) { path ->
            200 to if (path == shadowPath) page(shadow) else """{"data":{"chapters":[$noSlug,$other,$first]}}"""
        }
        val chapters = source.getChapterList(novel.copy(url = shadowPath))
        assertEquals(listOf(firstPath, firstPath.replace("DoQwZ1K8", "OtherId"), "$shadowPath/NoSlug"), chapters.map { it.url })
    }

    @Test fun `valid SSR details do not request the fallback`() = runBlocking {
        val requests = mutableListOf<String>()
        val source = source(requests) { path -> assertEquals("/fixture-book", path); 200 to page(title) }
        val actual = source.getNovelDetails(novel)
        assertEquals("Fixture Book", actual.title); assertEquals("Writer", actual.author)
        assertEquals(NovelStatus.COMPLETED, actual.status); assertTrue(actual.initialized)
        assertEquals(listOf("novelbuddy.me/fixture-book"), requests)
    }

    @Test fun `null SSR details recover through the site details API`() = runBlocking {
        val requests = mutableListOf<String>()
        val source = source(requests) { path -> when(path) {
            "/fixture-book" -> 200 to failedPage
            "/titles/by-slug/fixture-book?include=details" -> 200 to """{"success":true,"data":{"title":$title}}"""
            else -> error("Unexpected request $path")
        } }
        val actual = source.getNovelDetails(novel)
        assertEquals("Fixture Book", actual.title); assertEquals("/fixture-book", actual.url)
        assertEquals(listOf("Fantasy"), actual.genres); assertEquals(4.5f, actual.rating)
        assertTrue(actual.description!!.contains("story")); assertTrue(actual.initialized)
        assertEquals(listOf("novelbuddy.me/fixture-book", "api.novelbuddy.me/titles/by-slug/fixture-book?include=details"), requests)
    }

    @Test fun `partial SSR details recover instead of returning unusable metadata`() = runBlocking {
        for (initial in listOf("""{"id":"partial"}""", """{"id":"","name":"Partial"}""")) {
            val requests = mutableListOf<String>()
            val source = source(requests) { path -> if (path=="/fixture-book") 200 to page(initial) else 200 to """{"success":true,"data":{"title":$title}}""" }
            assertEquals("Fixture Book", source.getNovelDetails(novel).title)
            assertEquals(2, requests.size)
        }
    }

    @Test fun `chapter loading uses recovered identity and preserves API paths and order`() = runBlocking {
        val requests = mutableListOf<String>()
        val source = source(requests) { path -> when(path) {
            "/fixture-book" -> 200 to failedPage
            "/titles/by-slug/fixture-book?include=details" -> 200 to """{"success":true,"data":{"title":$title}}"""
            "/titles/fixture-id/chapters?cv=123" -> 200 to """{"data":{"chapters":[{"name":"Second","url":"/fixture-book/chapter-2-full-title","number":2,"updated_at":"2026-01-02T00:00:00Z"},{"name":"First","url":"/fixture-book/chapter-1-full-title","number":1,"updated_at":"2026-01-01T00:00:00Z"}]}}"""
            else -> error("Unexpected request $path")
        } }
        val chapters = source.getChapterList(novel)
        assertEquals(listOf("First", "Second"), chapters.map { it.name })
        assertEquals("/fixture-book/chapter-1-full-title", chapters[0].url)
        assertEquals(1f, chapters[0].chapterNumber); assertEquals(1767225600000L, chapters[0].uploadDate)
        assertEquals(3, requests.size)
    }

    @Test fun `unavailable fallback fails both entry points without inventing data or retrying`() {
        for (response in listOf("""{"success":false,"message":"Temporarily unavailable","data":null}""", """{"success":true,"data":{"title":null}}""", """{"success":true,"data":{"title":{"id":"partial"}}}""")) {
            for (chapters in listOf(false, true)) {
                val requests = mutableListOf<String>()
                val source = source(requests) { path -> if (path=="/fixture-book") 200 to failedPage else 200 to response }
                val error = assertThrows(IOException::class.java) { runBlocking { if (chapters) source.getChapterList(novel) else source.getNovelDetails(novel) } }
                assertTrue(error.message!!.contains("NovelBuddy")); assertEquals(2, requests.size)
            }
        }
    }

    @Test fun `HTTP errors cannot be accepted as successful title payloads`() {
        val requests = mutableListOf<String>()
        val source = source(requests) { path -> if (path=="/fixture-book") 200 to failedPage else 503 to """{"success":true,"data":{"title":$title}}""" }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
        assertTrue(error.message!!.contains("503")); assertEquals(2, requests.size)
    }

    @Test fun `failed chapter payloads cannot masquerade as an empty chapter list`() {
        val requests = mutableListOf<String>()
        val source = source(requests) { path -> if (path=="/fixture-book") 200 to page(title) else 200 to """{"success":false,"data":null}""" }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getChapterList(novel) } }
        assertTrue(error.message!!.contains("NovelBuddy")); assertEquals(2, requests.size)
    }

    @Test fun `a chapter list cut off below the stated count fails from page data and the details API`() {
        for (fromApi in listOf(false, true)) {
            val source = countedSource(stated = 3278, returned = 3000, fromApi = fromApi)
            val error = assertThrows(IOException::class.java) { runBlocking { source.getChapterList(novel) } }
            assertTrue(error.message!!.contains("3000 of 3278"))
        }
    }

    @Test fun `the first chapter beyond the allowed drift fails`() {
        val source = countedSource(stated = 22, returned = 1, fromApi = false)
        assertThrows(IOException::class.java) { runBlocking { source.getChapterList(novel) } }
    }

    @Test fun `a complete list and a small count drift are accepted`() = runBlocking {
        for (fromApi in listOf(false, true)) for (returned in listOf(3278, 3258, 3280)) {
            val chapters = countedSource(stated = 3278, returned = returned, fromApi = fromApi).getChapterList(novel)
            assertEquals(returned, chapters.size)
            assertEquals(1f, chapters.first().chapterNumber)
        }
    }

    private fun countedSource(stated: Int, returned: Int, fromApi: Boolean) = source(mutableListOf()) { path ->
        val key = if (fromApi) "chapters_count" else "chaptersCount"
        val counted = title.dropLast(1) + ""","stats":{"$key":$stated}}"""
        val list = (returned downTo 1).joinToString(",") { """{"name":"Chapter $it","url":"/fixture-book/chapter-$it","number":$it}""" }
        when {
            path == "/fixture-book" -> 200 to if (fromApi) failedPage else page(counted)
            path.startsWith("/titles/by-slug/") -> 200 to """{"success":true,"data":{"title":$counted}}"""
            else -> 200 to """{"success":true,"data":{"chapters":[$list]}}"""
        }
    }

    @Test fun `malformed fallback JSON reports the source failure with its cause`() {
        val requests = mutableListOf<String>()
        val source = source(requests) { path -> if (path=="/fixture-book") 200 to failedPage else 200 to "<html>Unavailable</html>" }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
        assertTrue(error.message!!.contains("NovelBuddy")); assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is JSONException })
        assertEquals(2, requests.size)
    }

    @Test fun `missing Next data fails explicitly rather than parsing unrelated HTML`() {
        val requests = mutableListOf<String>()
        val source = source(requests) { 200 to "<html><title>Upstream unavailable</title></html>" }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
        assertTrue(error.message!!.contains("NovelBuddy")); assertEquals(1, requests.size)
    }

    @Test fun `malformed SSR JSON reports source context and retains the parser cause`() {
        val requests = mutableListOf<String>()
        val source = source(requests) { 200 to """<script id="__NEXT_DATA__" type="application/json">{invalid</script>""" }
        val error = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
        assertTrue(error.message!!.contains("NovelBuddy"))
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is JSONException })
        assertEquals(1, requests.size)
    }
}
