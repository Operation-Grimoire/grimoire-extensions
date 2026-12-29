package io.grimoire.extension.en.zlibrary

import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.network.SourceCookies
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.feature.MultiLanguageSource
import io.grimoire.api.source.feature.PopularSource
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.api.util.richDescription
import io.grimoire.extensions.lib.MirroredEpubSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

@SourceInfo(
    name = "Z-Library",
    lang = Language.MULTI,
    baseUrl = "https://z-lib.gd",
    versionCode = 40,
)
class ZLibrary :
    MirroredEpubSource(DEFAULT_MIRRORS),
    PopularSource,
    SearchSource,
    MultiLanguageSource,
    WebViewLoginSource {

    override val name = "Z-Library"
    override val lang = Language.MULTI

    // A self-redirect setting __diamwall is a browser challenge even on the
    // first request. Let fetch() classify it before OkHttp can replay it.
    override val client = super.client.newBuilder().addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        val url = response.request.url
        if (response.isRedirect && response.header("Location")?.let { url.resolve(it) } == url &&
            response.headers("Set-Cookie").any { header ->
                header.trimStart().startsWith("__diamwall=", ignoreCase = true) &&
                    header.substringAfter('=').substringBefore(';').isNotEmpty()
            }
        ) {
            response.newBuilder().removeHeader("Location").build()
        } else {
            response
        }
    }.build()

    // Enabled content languages. Empty = no filter. Z-Library's search ignores
    // any language parameter (verified), so this is applied client-side by
    // dropping non-matching results.
    @Volatile
    private var enabledLanguages: Set<Language> = emptySet()

    // --- WebViewLoginSource ---------------------------------------------------

    // Keep browser login on the selected mirror.
    override val loginUrl: String
        get() = "$baseUrl/login"

    // Login can involve several same-origin redirects. Let the user close the browser.
    override val loginSuccessUrl: String? get() = null

    // Z-Library issues `remix_userid` (+ `remix_userkey`) cookies on sign-in;
    // a logged-out jar has neither (or `remix_userid=0`).
    override suspend fun isLoggedIn(): Boolean = withContext(Dispatchers.IO) {
        val raw = SourceCookies.header(baseUrl)
        val userId = cookieValue(raw, "remix_userid")
        (!userId.isNullOrBlank() && userId != "0") ||
            !cookieValue(raw, "remix_userkey").isNullOrBlank()
    }

    override suspend fun logout(): Unit = withContext(Dispatchers.IO) {
        val origin = baseUrl
        val host = origin.toHttpUrlOrNull()?.host ?: return@withContext
        // The built-in sites are dedicated to Z-Library. A custom origin may
        // share cookies with unrelated services, so limit expiry there.
        val dedicated = origin in DEFAULT_MIRRORS
        val scopes = if (dedicated) listOf(origin, "https://www.$host") else listOf(origin)
        val names = SourceCookies.header(origin).split(';').map { it.substringBefore('=').trim() }
            .filter { it.isNotEmpty() && (dedicated || it.startsWith("remix_")) }
        for (name in names) for (scope in scopes) {
            SourceCookies.set(scope, "$name=; $COOKIE_EXPIRY")
            for (domain in listOf(host, ".$host")) {
                SourceCookies.set(scope, "$name=; Domain=$domain; $COOKIE_EXPIRY")
            }
        }
        SourceCookies.flush()
    }

    // --- MultiLanguageSource --------------------------------------------------

    override suspend fun availableLanguages(): List<Language> = listOf(
        Language.EN, Language.ES, Language.PT, Language.FR, Language.DE, Language.IT,
        Language.NL, Language.RU, Language.UK, Language.PL, Language.CS, Language.RO,
        Language.EL, Language.TR, Language.AR, Language.HE, Language.HI, Language.BN,
        Language.ZH, Language.JA, Language.KO, Language.VI, Language.TH, Language.ID,
        Language.SV, Language.NO, Language.DA, Language.FI, Language.HU, Language.FA,
    )

    override fun setEnabledLanguages(languages: Set<Language>) {
        enabledLanguages = languages.filter { it != Language.MULTI && it != Language.UNKNOWN }.toSet()
    }

    // --- Listings (always EPUB-constrained) -----------------------------------

    override suspend fun getPopularNovels(page: Int): List<Novel> =
        if (page != 1) emptyList() else onMirror { host -> parseShelf(page("$host/")) }

    override fun checkMirror(host: String) {
        parseShelf(page("$host/"))
    }

    override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> =
        onMirror { host ->
            val url = host.toHttpUrlOrNull()!!.newBuilder()
                .addPathSegment("s")
                .addPathSegment(query.trim())
                .addQueryParameter("extensions[]", "EPUB")
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build()
            parseSearch(page(url.toString()))
        }

    private fun bookPath(base: String, value: String): String? =
        resolve(base, value)?.toHttpUrlOrNull()?.encodedPath?.takeIf { it.startsWith("/book/") && it.length > 6 }

    private fun parseSearch(doc: Document): List<Novel> {
        val cards = doc.select("z-bookcard, .resItemBox, .book-card, .book-item")
        if (cards.isEmpty()) {
            if (doc.selectFirst(".no-results, .notFound") != null ||
                doc.text().contains("no results", true) || doc.text().contains("nothing found", true)
            ) return emptyList()
            checkAccess(doc)
            throw ContentFailure("Unrecognized Z-Library search page.")
        }
        var sawEpub = false
        val novels = cards.mapNotNull { card ->
            val format = card.attr("extension").ifBlank { card.attr("data-extension") }.ifBlank {
                card.selectFirst(".bookProperty.property__file, .extension, .format")?.text().orEmpty()
                    .substringAfter(':').substringBefore(',').trim()
            }
            if (!format.equals("epub", true)) return@mapNotNull null
            sawEpub = true
            val link = card.selectFirst("h3 a[href], .title a[href], a[href*=/book/]")
            val path = bookPath(doc.baseUri(), card.attr("href").ifBlank { link?.attr("href").orEmpty() })
                ?: return@mapNotNull null
            val language = toLanguage(card.attr("language").ifBlank {
                card.selectFirst(".language, .property_language .property_value")?.text().orEmpty()
            })
            val title = card.selectFirst("[slot=title], .title, h3")?.text().orEmpty()
                .ifBlank { card.attr("title") }.ifBlank { link?.text().orEmpty() }
            if (title.isBlank()) return@mapNotNull null
            Novel(
                url = path,
                title = title.trim(),
                language = language,
                author = card.selectFirst("[slot=author], .author, .authors a")?.text()?.ifBlank { null },
                thumbnailUrl = card.selectFirst("img")?.imageUrl(doc.baseUri()),
                status = NovelStatus.COMPLETED,
            )
        }.distinctBy { it.url }
        if (sawEpub && novels.isEmpty()) throw ContentFailure("Missing Z-Library book links.")
        return novels.filter { enabledLanguages.isEmpty() || it.language == Language.UNKNOWN || it.language in enabledLanguages }
    }

    private fun parseShelf(doc: Document): List<Novel> {
        if (doc.selectFirst("z-bookcard") != null) return parseSearch(doc)
        // Each shelf entry is `<a href="…/book/<id>/<slug>.html"><z-cover
        // author="…" title="…"><img src="<absolute CDN>" alt="Author — Title"/>
        // </z-cover></a>`. Prefer the z-cover attributes, falling back to the
        // img alt ("Author — Title", em dash). Some books appear twice (with and
        // without `?dsource=mostpopular`); strip the query and de-dup by URL.
        return doc.select("a[href*=/book/]").mapNotNull { link ->
            val img = link.selectFirst("img")
            val href = bookPath(doc.baseUri(), link.attr("href"))
                ?: return@mapNotNull null
            val cover = link.selectFirst("z-cover")
            val alt = img?.attr("alt").orEmpty().trim().ifEmpty { img?.attr("title").orEmpty().trim() }
            val altAuthor: String?
            val altTitle: String
            if (" — " in alt) {
                val parts = alt.split(" — ", limit = 2)
                altAuthor = parts[0].trim().takeIf { it.isNotEmpty() }
                altTitle = parts[1].trim()
            } else {
                altAuthor = null
                altTitle = alt
            }
            val title = cover?.attr("title")?.trim()?.takeIf { it.isNotEmpty() } ?: altTitle
            if (title.isEmpty()) return@mapNotNull null
            Novel(
                url = href,
                title = title,
                language = Language.UNKNOWN,
                author = cover?.attr("author")?.trim()?.takeIf { it.isNotEmpty() } ?: altAuthor,
                thumbnailUrl = img?.imageUrl(doc.baseUri()),
                status = NovelStatus.COMPLETED,
            )
        }.distinctBy { it.url }.ifEmpty {
            checkAccess(doc)
            throw ContentFailure("No Z-Library shelf found.")
        }
    }

    private fun isLoginRedirect(url: HttpUrl): Boolean {
        if (url.host.startsWith("singlelogin.")) return true
        val segments = url.pathSegments.map { it.lowercase() }.filter { it.isNotEmpty() }
        val first = segments.firstOrNull().orEmpty()
        val second = segments.getOrNull(1).orEmpty()
        if (first.startsWith("login") || first in LOGIN_SEGMENTS) return true
        if ((first in ACCOUNT_SEGMENTS || first.length == 2) &&
            (second.startsWith("login") || second in LOGIN_SEGMENTS)
        ) return true
        if (segments.isEmpty() && url.queryParameterNames.any { it.equals("redirect", true) }) return true
        return false
    }

    private fun hasSessionCookie(origin: String): Boolean {
        val raw = SourceCookies.header(origin)
        val userId = cookieValue(raw, "remix_userid")
        return (!userId.isNullOrBlank() && userId != "0") ||
            !cookieValue(raw, "remix_userkey").isNullOrBlank()
    }

    private fun isHomepageRedirect(requestedHost: String, final: HttpUrl?, isHomepageTitle: Boolean): Boolean {
        if (isHomepageTitle) return true
        if (final == null || !final.host.equals(requestedHost, true)) return false
        val segments = final.pathSegments.filter { it.isNotEmpty() }
        return segments.isEmpty() || (segments.size == 1 && segments[0].length == 2)
    }

    // HTML <base> affects relative links, never the URL reached by OkHttp.
    private fun Document.responseUrl(): String = location().ifBlank { baseUri() }

    private fun book(host: String, novel: Novel, onHomepage: (String?) -> Unit): Document {
        val path = bookPath(host, novel.url) ?: throw ActionRequired("Invalid Z-Library book URL.")
        val (doc, redirectCode) = fetch("$host$path").use { response ->
            val page = Jsoup.parse(response.body!!.string(), response.request.url.toString())
            page to response.priorResponse?.takeIf { it.isRedirect }?.code
        }
        checkAccess(doc)
        val location = doc.responseUrl()
        val final = location.toHttpUrlOrNull()
        if (final != null && isLoginRedirect(final)) {
            throw ActionRequired("Sign in to Z-Library using the source browser.")
        }
        val isHomepage = doc.title().contains("largest e-book library", true)
        // Any book page is accepted, including another host or a canonical edition
        // with a different ID. Anything else (the homepage, a parked or dead mirror)
        // is retried on the next mirror; the message is reported if all of them do so.
        if (bookPath(host, location) == null || isHomepage) {
            val requestedHost = host.toHttpUrlOrNull()?.host ?: host
            val destinationHost = final?.host ?: host
            val destinationPath = final?.encodedPath ?: "/"
            val status = redirectCode?.let { "HTTP $it: " }.orEmpty()
            val detail = "$status$requestedHost redirected to $destinationHost ($destinationPath)"
            // A cookie can outlive the server session. A real redirect to the
            // homepage still warrants a sign-in prompt if all mirrors fail.
            if (isHomepageRedirect(requestedHost, final, isHomepage) &&
                (redirectCode != null || !hasSessionCookie(host))
            ) {
                onHomepage(if (redirectCode != null) detail else null)
            }
            throw ContentFailure(
                "Book redirected away from $requestedHost ($detail). " +
                    "Sign in to Z-Library in the source browser or set a working mirror in Source Settings.",
                mirrorLevel = true,
            )
        }
        return doc
    }

    private suspend fun <T> withBookMirror(novel: Novel, operation: (String, Document) -> T): T {
        var sawLoggedOutHomepage = false
        var redirectDetail: String? = null
        try {
            return onMirror { host ->
                val doc = book(host, novel) { detail ->
                    if (detail == null) sawLoggedOutHomepage = true
                    else if (redirectDetail == null) redirectDetail = detail
                }
                operation(host, doc)
            }
        } catch (e: ContentFailure) {
            // A fallback can serve the homepage with HTTP 200 while only
            // the active mirror has a session. Keep the mirror hint then.
            if (e.mirrorLevel && (redirectDetail != null || (sawLoggedOutHomepage && !hasSessionCookie(baseUrl)))) {
                val context = redirectDetail?.let { " $it." }.orEmpty()
                throw ActionRequired("Sign in to Z-Library using the source browser.$context").apply {
                    e.suppressed.forEach(::addSuppressed)
                }
            }
            throw e
        }
    }

    override suspend fun getNovelDetails(novel: Novel): Novel = withBookMirror(novel) { host, doc ->
        val pageUrl = doc.baseUri()
        fun meta(prop: String) =
            doc.selectFirst("meta[property=og:$prop], meta[name=$prop]")
                ?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val ogTitle = meta("title").orEmpty()
        // og:title is "<Title> | <Author> | download on Z-Library"; prefer the
        // page heading, else take the part before the first separator.
        val title = doc.selectFirst("h1[itemprop=name], h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: ogTitle.substringBefore(" | ").trim().takeIf { it.isNotEmpty() }
            ?: throw ContentFailure("Missing Z-Library book title.")
        val description = doc.selectFirst("#bookDescriptionBox, [itemprop=description]")
            ?.richDescription()?.takeIf { it.isNotBlank() }
            ?: meta("description")
        val author = doc.selectFirst("a.color1[title], [itemprop=author], .book-property__author a")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val cover = doc.selectFirst(
            ".details-book-cover-container img, z-cover img, .z-book-cover img, img.cover",
        )?.imageUrl(pageUrl) ?: meta("image")?.let { resolve(pageUrl, it) }
        val genres = doc.select(".property_categories a, a[href*=/category/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val language = toLanguage(
            doc.selectFirst(
                ".property_language .property_value, [itemprop=inLanguage], " +
                    ".bookProperty.property_language .property_value",
            )?.text()?.trim(),
        )
        Novel(
            url = bookPath(host, novel.url)!!,
            title = title,
            language = language,
            thumbnailUrl = cover,
            author = author,
            description = description,
            genres = genres,
            status = NovelStatus.COMPLETED,
            initialized = true,
        )
    }

    // --- EpubSource -----------------------------------------------------------

    private fun checkAccess(doc: Document) {
        val text = doc.text().lowercase()
        val location = doc.responseUrl().toHttpUrlOrNull()
        when {
            "download limit reached" in text || "daily limit reached" in text ||
                "reached your daily download limit" in text || "daily download limit exceeded" in text ->
                throw ActionRequired("Daily download limit reached. Try again after it resets.")
            "please log in" in text || "sign in to download" in text || "authorization required" in text ||
                (doc.selectFirst("form[action*=login] input[type=password]") != null && downloadLink(doc) == null) ->
                throw ActionRequired("Sign in to Z-Library using the source browser.")
            location?.host?.startsWith("reader.") == true || location?.encodedPath?.contains("/read/") == true ->
                throw ActionRequired("Z-Library returned its online reader. Sign in or choose an EPUB edition.")
        }
    }

    // Only follow explicit download links. Do not reconstruct scripted tokens.
    private fun downloadLink(doc: Document): String? {
        val candidates = doc.select("[data-download-url], a[download], a[href$=.epub], a[href*=/dl/], a.addDownloadedBook")
        val scripted = doc.select("script").any { "addDownloadedBook" in it.data() }
        // On scripted pages the button href can be a placeholder that returns 204.
        // Prefer a separate direct link, retaining the button for older static pages.
        return candidates.sortedBy { it.hasClass("addDownloadedBook") }.firstNotNullOfOrNull { link ->
            if (link.hasClass("reader-link")) return@firstNotNullOfOrNull null
            val raw = link.attr("data-download-url").ifBlank {
                if (link.hasClass("addDownloadedBook") && (scripted || link.hasAttr("onclick"))) {
                    return@firstNotNullOfOrNull null
                }
                link.attr("href")
            }
            resolve(doc.baseUri(), raw)?.takeUnless { "/read/" in it || "reader." in it }
        }
    }

    private fun refreshLink(doc: Document): String? {
        val content = doc.selectFirst("meta[http-equiv=refresh]")?.attr("content") ?: return null
        val raw = Regex("""(?i)url\s*=\s*(.+)""").find(content)?.groupValues?.get(1) ?: return null
        return resolve(doc.baseUri(), raw.trim().trim('\'', '"'))?.takeUnless { "/read/" in it || "reader." in it }
    }

    override suspend fun getEpub(novel: Novel): ByteArray = withBookMirror(novel) { _, book ->
        var doc = book
        val format = doc.selectFirst(".property_file .property_value, [itemprop=bookFormat]")?.text()
        if (!format.isNullOrBlank() && !format.contains("epub", true)) {
            throw ActionRequired("EPUB unavailable. Choose an EPUB edition.")
        }
        val visited = mutableSetOf<String>()
        repeat(4) { hop ->
            val url = downloadLink(doc) ?: (if (hop > 0) refreshLink(doc) else null)
                ?: if (doc.selectFirst("a.addDownloadedBook") != null) {
                    throw ActionRequired("This download requires the website. Open the book in a browser.")
                } else {
                    throw ContentFailure("No EPUB link. Sign in or choose an EPUB edition.")
                }
            if (!visited.add(url)) throw ContentFailure("Repeated Z-Library download link.")
            fetch(url, doc.responseUrl()).use { response ->
                if (response.code == 204) throw ActionRequired(
                    "No file returned (HTTP 204). Open the book in a browser to check download availability.",
                )
                if (!response.header("Content-Type").orEmpty().contains("html", true) &&
                    !response.peekBody(128).string().trimStart().startsWith("<")
                ) return@withBookMirror epub(response)
                doc = Jsoup.parse(response.body!!.string(), response.request.url.toString())
                checkAccess(doc)
            }
        }
        throw ContentFailure("Too many Z-Library download redirects.")
    }

    // Map a Z-Library language name (e.g. "English") to a [Language] by its
    // English display name; unknown / blank -> [Language.UNKNOWN].
    private fun toLanguage(name: String?): Language {
        val n = name?.trim()?.takeIf { it.isNotEmpty() } ?: return Language.UNKNOWN
        return Language.entries.firstOrNull { it.displayName.equals(n, ignoreCase = true) }
            ?: Language.UNKNOWN
    }

    private fun cookieValue(rawCookies: String, name: String): String? =
        rawCookies.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotEmpty() }

    companion object {
        private val LOGIN_SEGMENTS = setOf("login", "signin", "sign-in", "auth", "sso", "oauth")
        private val ACCOUNT_SEGMENTS = setOf("users", "user", "account", "accounts")
        private val DEFAULT_MIRRORS = listOf(
            "https://z-lib.gd",
            "https://z-lib.gl",
            "https://z-library.ec",
        )
        private const val COOKIE_EXPIRY =
            "Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/"
    }
}
