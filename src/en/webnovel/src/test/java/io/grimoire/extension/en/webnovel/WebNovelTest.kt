package io.grimoire.extension.en.webnovel

import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.network.SourceBrowserCookies
import io.grimoire.api.network.SourceCookieStore
import io.grimoire.api.network.SourceHttpPlatform
import io.grimoire.api.network.SourceNetwork
import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/** The fixtures keep the markup of Webnovel's real pages, with made-up books and text. */
class WebNovelTest {

    /** Answers every request with [body]; no cookies, like a first visit. */
    private object Network : SourceHttpPlatform, SourceBrowserCookies {
        var status = 200
        var body = ""
        val requested = mutableListOf<String>()
        override val cookieJar = CookieJar.NO_COOKIES
        override val cookies = object : SourceCookieStore {
            override fun cookieHeader(url: HttpUrl) = ""
            override fun setCookie(url: HttpUrl, header: String) = Unit
            override fun flush() = Unit
        }
        override val userAgent = "test"
        override val interceptors = listOf(
            Interceptor {
                requested += it.request().url.toString()
                Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("fixture").body(body.toResponseBody()).build()
            },
        )
    }

    private val source = run {
        SourceNetwork.install(Network)
        WebNovel()
    }

    private val novel = Novel(url = "/book/$BOOK", title = "The Lantern Keeper", language = Language.EN)

    private fun serve(body: String, status: Int = 200) {
        Network.requested.clear()
        Network.body = body
        Network.status = status
    }

    private fun resource(name: String): String =
        checkNotNull(javaClass.classLoader?.getResource(name)) { "missing fixture $name" }.readText()

    private fun chapters(body: String): List<Chapter> {
        serve(body)
        return runBlocking { source.getChapterList(novel) }
    }

    private fun pages(body: String, chapterId: String): List<String> {
        serve(body)
        val chapter = Chapter(url = "https://m.webnovel.com/book/$BOOK/$chapterId", name = "x")
        return runBlocking { source.getPageList(chapter) }.map { (it.content as PageContent.Text).text }
    }

    // --- Chapter list --------------------------------------------------------

    @Test
    fun `desktop catalog lists every volume in reading order`() {
        val chapters = chapters(resource("catalog-desktop.html"))
        assertEquals(
            listOf("Author's Note", "The First Light", "Oil & Smoke (2)", "Chapter_3"),
            chapters.map { it.name },
        )
        assertEquals(listOf(1f, 2f, 3f, 4f), chapters.map { it.chapterNumber })
        assertEquals(listOf(false, false, false, true), chapters.map { it.locked })
    }

    @Test
    fun `chapter list needs a single request and no cookies`() {
        chapters(resource("catalog-desktop.html"))
        assertEquals(listOf("https://www.webnovel.com/book/$BOOK/catalog"), Network.requested)
    }

    @Test
    fun `mobile catalog keeps its urls, dates and locks`() {
        val chapters = chapters(resource("catalog-mobile.html"))
        assertEquals(listOf("The First Light", "Chapter_3"), chapters.map { it.name })
        assertEquals(
            listOf(
                "https://m.webnovel.com/book/$BOOK/20000000000000001",
                "https://m.webnovel.com/book/$BOOK/20000000000000003",
            ),
            chapters.map { it.url },
        )
        assertEquals(listOf(1773187142000L, 1773187304000L), chapters.map { it.uploadDate })
        assertEquals(listOf(false, true), chapters.map { it.locked })
    }

    @Test
    fun `both layouts give a chapter the same url`() {
        val desktop = chapters(resource("catalog-desktop.html")).associate { it.name to it.url }
        val mobile = chapters(resource("catalog-mobile.html")).associate { it.name to it.url }
        assertEquals(mobile, desktop.filterKeys(mobile::containsKey))
    }

    @Test
    fun `the read button and latest release are not chapters`() {
        val chapters = chapters(
            """
            <a id="j_read" href="/book/s_$BOOK/one_20000000000000001" title="read">Read</a>
            <a class="lst-chapter" href="/book/s_$BOOK/nine_20000000000000009">Chapter 9: Nine</a>
            <div class="j_catalog_list"><ol><li>
              <a href="/book/s_$BOOK/one_20000000000000001" title="One"><strong>One</strong></a>
            </li></ol></div>
            """,
        )
        assertEquals(listOf("One"), chapters.map { it.name })
    }

    @Test
    fun `a page without chapters is an error`() {
        for (body in listOf("", "<title>WebNovel</title><a href=\"/book/other_9/one_1\">One</a>")) {
            val error = assertThrows(IOException::class.java) { chapters(body) }
            assertTrue(error.message!!.contains("found no chapters"), error.message)
        }
    }

    @Test
    fun `an HTTP error is reported instead of an empty list`() {
        serve("<h1>Access denied</h1>", status = 403)
        val list = assertThrows(IOException::class.java) { runBlocking { source.getChapterList(novel) } }
        val details = assertThrows(IOException::class.java) { runBlocking { source.getNovelDetails(novel) } }
        for (error in listOf(list, details)) assertTrue(error.message!!.contains("HTTP 403"), error.message)
    }

    // --- Chapter content -----------------------------------------------------

    @Test
    fun `desktop chapter text is read from the page`() {
        assertEquals(
            listOf("The lamp was cold.", "She lit it anyway."),
            pages(desktopChapter(locked = false), "20000000000000001"),
        )
    }

    @Test
    fun `desktop teaser of a locked chapter is refused`() {
        val error = assertThrows(IOException::class.java) { pages(desktopChapter(locked = true), "20000000000000003") }
        assertTrue(error.message!!.contains("locked"), error.message)
    }

    @Test
    fun `mobile chapter text and lock come from the embedded data`() {
        fun page(auth: Int) = """<script id="__NEXT_DATA__" type="application/json">{"props":{"initialState":
            {"entities":{"chapter":{"20000000000000001":{"isAuth":$auth,
            "contents":[{"content":"<p>The lamp was cold.</p>"}]}}}}}}</script>"""
        assertEquals(listOf("The lamp was cold."), pages(page(1), "20000000000000001"))
        assertThrows(IOException::class.java) { pages(page(0), "20000000000000001") }
    }

    private fun desktopChapter(locked: Boolean) = """
        <div class="j_contentWrap"><div class="chapter_content" data-islock="${if (locked) 1 else 0}" data-price="15">
          <div class="cha-content ${if (locked) "_lock" else ""}" data-report-l1="3"><div class="cha-words">
            <div class="db cha-paragraph pr"><div class="dib pr"><p>The lamp was cold.</p><i class="icon"></i></div></div>
            <div class="db cha-paragraph pr"><div class="dib pr"><p>She lit it anyway.</p><i class="icon"></i></div></div>
          </div></div>
        </div></div>
    """

    private companion object {
        const val BOOK = "10000000000000005"
    }
}
