package io.grimoire.extension.all.libgen

import io.grimoire.api.model.filter.Filter
import io.grimoire.api.model.lang.Language
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.feature.MultiLanguageSource
import io.grimoire.api.source.feature.SearchSource
import io.grimoire.extensions.lib.MirroredEpubSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

@SourceInfo(
    name = "Library Genesis",
    lang = Language.MULTI,
    baseUrl = "https://libgen.bz",
    versionCode = 12,
)
class LibGen :
    MirroredEpubSource(DEFAULT_MIRRORS),
    SearchSource,
    MultiLanguageSource {

    override val name = "Library Genesis"
    override val lang = Language.MULTI

    // Enabled content languages. Empty = no filter. This fork has no reliable
    // server-side language filter, so it is also applied client-side.
    @Volatile
    private var enabledLanguages: Set<Language> = emptySet()

    // --- MultiLanguageSource --------------------------------------------------

    override suspend fun availableLanguages(): List<Language> = LANGUAGE_CODES.keys.toList()

    override fun setEnabledLanguages(languages: Set<Language>) {
        enabledLanguages = languages.filter { it != Language.MULTI && it != Language.UNKNOWN }.toSet()
    }

    // --- Listings (always EPUB-constrained) -----------------------------------

    // This fork exposes no popularity or recency metric, so the source offers
    // only Search (no fake Popular/Latest tabs that would just echo a seeded
    // browse).
    override suspend fun searchNovels(query: String, page: Int, filters: List<Filter<*>>): List<Novel> =
        onMirror { host -> parseResults(search(host, query.trim(), page)) }

    override fun checkMirror(host: String) {
        parseResults(search(host, BROWSE_SEED, 1, covers = false))
    }

    // Built in LibGen's "Google mode" (gmode=on): `ext:epub` constrains to EPUB
    // and `lang:<iso639-2>` to a language — both server-side. Several enabled
    // languages can't be OR'd in one query, so the request rotates through them
    // by page (each page is one language; paging surfaces the rest).
    private fun search(host: String, query: String, page: Int, covers: Boolean = true): Document {
        val codes = enabledLanguages.sortedBy { it.code }.mapNotNull { LANGUAGE_CODES[it] }
        val offset = (page - 1).coerceAtLeast(0)
        val lang = if (codes.isEmpty()) null else codes[offset % codes.size]
        val number = 1 + offset / codes.size.coerceAtLeast(1)
        val req = buildList {
            when {
                query.isNotBlank() -> add(query)
                lang == null -> add(BROWSE_SEED)
            }
            add("ext:epub")
            lang?.let { add("lang:$it") }
        }.joinToString(" ")
        val url = host.toHttpUrlOrNull()!!.newBuilder()
            .addPathSegment("index.php")
            .addQueryParameter("req", req)
            .addQueryParameter("columns[]", "t")
            .addQueryParameter("objects[]", "f")
            .addQueryParameter("topics[]", "f")
            .addQueryParameter("topics[]", "l")
            .addQueryParameter("curtab", "f")
            .addQueryParameter("res", SEARCH_RESULTS_PER_PAGE.toString())
            .addQueryParameter("gmode", "on")
            .apply {
                if (covers) addQueryParameter("covers", "on")
                if (number > 1) addQueryParameter("page", number.toString())
            }
            .build()
        return page(url.toString(), "$host/")
    }

    private fun parseResults(doc: Document): List<Novel> {
        val rows = doc.select("tr:has(td), .book-card, .book-item")
        var sawEpub = false
        val novels = rows.mapNotNull { row ->
            val cells = if (row.tagName().equals("tr", true)) row.select("td") else emptyList()
            val format = row.attr("data-extension").ifBlank { row.selectFirst(".extension, .format")?.text().orEmpty() }
            if (!format.equals("epub", true) && cells.none { it.text().equals("epub", true) }) return@mapNotNull null
            sawEpub = true
            val links = row.select("a[href*=edition.php]")
            val edition = links.firstOrNull { it.text().isNotBlank() } ?: links.firstOrNull()
            val title = edition?.text()?.ifBlank { null } ?: row.selectFirst(".title, h3")?.text()?.ifBlank { null }
                ?: return@mapNotNull null
            val md5 = hash(row.attr("data-md5")) ?: row.select("a[href*=md5]")
                .firstNotNullOfOrNull { hashFromUrl(it.absUrl("href")) } ?: return@mapNotNull null
            val id = edition?.absUrl("href")?.toHttpUrlOrNull()?.queryParameter("id")
                ?: row.attr("data-edition-id")
            val language = row.selectFirst(".language")?.text() ?: cells.getOrNull(cells.size - 5)?.text()
            val author = row.selectFirst(".author")?.text() ?: cells.getOrNull(cells.size - 8)?.text()
            val cover = row.select("img").firstNotNullOfOrNull { it.coverUrl(doc.baseUri()) }
            listing(id, md5, title, language, author, cover)
        }
        if (novels.isNotEmpty()) return filterLanguages(novels)
        // Some mirrors expose the file records as JSON embedded alongside the table.
        val json = doc.selectFirst("script[type=application/json]")?.data()
            ?: doc.body().ownText().takeIf { it.startsWith("{") }
        if (json != null) {
            val records = try {
                JSONObject(json)
            } catch (_: org.json.JSONException) {
                null
            }
            val files = records?.keys()?.asSequence()?.mapNotNull { key ->
                val file = records.optJSONObject(key) ?: return@mapNotNull null
                if (!file.optString("extension").equals("epub", true)) return@mapNotNull null
                val editions = file.optJSONObject("editions") ?: return@mapNotNull null
                val edition = editions.keys().asSequence().firstNotNullOfOrNull { editions.optJSONObject(it) }
                val md5 = hash(file.optString("md5")) ?: return@mapNotNull null
                listing(edition?.optString("e_id"), md5, file.optString("title").ifBlank {
                    file.optString("locator").substringBeforeLast('.')
                }, file.optString("language"), file.optString("author"), null)
            }?.toList().orEmpty()
            if (files.isNotEmpty()) return filterLanguages(files)
        }
        if (doc.select("a[href*=curtab=f] .badge").any { it.text() == "0" } ||
            doc.text().contains("no results", true) || (!sawEpub && doc.selectFirst("a[href*=edition.php]") != null)
        ) return emptyList()
        throw ContentFailure("Unrecognized LibGen search page.", mirrorLevel = true)
    }

    private fun filterLanguages(novels: List<Novel>): List<Novel> =
        novels.filter { enabledLanguages.isEmpty() || it.language in enabledLanguages }.distinctBy { it.url }

    private fun listing(
        id: String?, md5: String, title: String, language: String?, author: String?, cover: String?,
    ): Novel? {
        if (id.isNullOrEmpty() || !id.all { it.isDigit() } || title.isBlank()) return null
        val langs = language?.split(';', ',')?.map { toLanguage(it) }.orEmpty()
        return Novel(
            url = "/edition.php?id=$id&md5=$md5",
            title = title.trim(),
            language = langs.firstOrNull { it in enabledLanguages } ?: langs.firstOrNull() ?: Language.UNKNOWN,
            author = author?.removePrefix("by ")?.trim()?.ifEmpty { null },
            thumbnailUrl = cover,
            status = NovelStatus.COMPLETED,
        )
    }

    private fun hash(value: String?) = value?.takeIf { it.matches(Regex("[0-9a-fA-F]{32}")) }?.lowercase()
    private fun hashFromUrl(value: String) = hash(value.toHttpUrlOrNull()?.queryParameter("md5"))

    override suspend fun getNovelDetails(novel: Novel): Novel = onMirror { host ->
        val old = resolve(host, novel.url)?.toHttpUrlOrNull()
        val id = old?.queryParameter("id")?.takeIf { it.matches(Regex("[0-9]+")) }
            ?: throw ActionRequired("Missing LibGen edition ID. Search for the book again.")
        val path = "/edition.php?id=$id"
        val doc = page("$host$path", "$host/")
        val md5 = hash(old.queryParameter("md5")) ?: doc.select("tr").firstNotNullOfOrNull { row ->
            if (row.select("td").none { it.text().equals("epub", true) } &&
                !row.text().contains(Regex("""(?i)extension:\s*epub\b"""))
            ) null
            else row.select("a[href*=md5]").firstNotNullOfOrNull { hashFromUrl(it.absUrl("href")) }
        } ?: throw ContentFailure("EPUB unavailable for this edition.")
        novelDetailsParse(doc, "$path&md5=$md5")
    }

    private fun novelDetailsParse(doc: Document, path: String): Novel {
        val pageUrl = doc.baseUri()
        val meta = doc.select("p:has(strong)").mapNotNull { p ->
            val label = p.selectFirst("strong")?.text()?.trim().orEmpty()
            if (label.isEmpty() || !label.endsWith(":")) return@mapNotNull null
            val key = label.removeSuffix(":").trim().lowercase()
            val value = p.text().removePrefix(label).trim()
            if (value.isEmpty()) null else key to value
        }.toMap()
        fun field(prefix: String) = meta.entries.firstOrNull { it.key.startsWith(prefix) }?.value
        val title = field("title")
            ?: doc.selectFirst("[itemprop=name], h1.book-title")?.text()?.ifBlank { null }
            ?: doc.title().takeIf { it.startsWith("LG+:") }?.removePrefix("LG+:")?.substringBefore("{")?.trim()
            ?: throw ContentFailure("Unrecognized LibGen edition page.")
        val description = listOfNotNull(
            field("publisher")?.let { "Publisher: $it" },
            field("year")?.let { "Year: $it" },
        ).joinToString("\n").takeIf { it.isNotEmpty() }
        val genres = field("tags")?.split(';', ',')
            ?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty()
        return Novel(
            url = path,
            title = title,
            language = toLanguage(field("language")),
            author = field("author")?.removePrefix("by ")?.trim()?.takeIf { it.isNotEmpty() },
            // Match lazy-loaded cover attributes and skip 0-byte /editioncovers/ placeholders.
            thumbnailUrl = doc.select(DETAIL_COVER_SELECTOR).firstNotNullOfOrNull { it.coverUrl(pageUrl) },
            description = description,
            genres = genres,
            status = NovelStatus.COMPLETED,
            initialized = true,
        )
    }

    private fun Element.coverUrl(base: String): String? =
        COVER_ATTRS.firstNotNullOfOrNull { attr ->
            attr(attr).takeUnless { src -> "blank.png" in src || "/editioncovers/" in src }
                ?.let { src -> resolve(base, src) }
        }

    // --- EpubSource -----------------------------------------------------------

    override suspend fun getEpub(novel: Novel): ByteArray = onMirror { host ->
        val md5 = resolve(host, novel.url)?.let(::hashFromUrl)
            ?: throw ActionRequired("Missing LibGen file ID. Refresh the book details.")
        val gateway = page("$host/ads.php?md5=$md5", "$host/")
        val target = gateway.select("a[href*=get.php], a[download], [data-download-url]")
            .firstNotNullOfOrNull { link ->
                resolve(gateway.baseUri(), link.attr("data-download-url").ifBlank { link.attr("href") })
            } ?: throw ContentFailure("No EPUB link on the LibGen download page.")
        fetch(target, gateway.baseUri()).use { epub(it) }
    }

    // Map a LibGen language name (e.g. "English") to a [Language] by its English
    // display name; unknown / blank -> [Language.UNKNOWN].
    private fun toLanguage(name: String?): Language {
        val n = name?.trim()?.takeIf { it.isNotEmpty() } ?: return Language.UNKNOWN
        return Language.entries.firstOrNull { it.displayName.equals(n, ignoreCase = true) }
            ?: Language.UNKNOWN
    }

    companion object {
        // Seed for empty searches and configuration validation.
        private const val BROWSE_SEED = "novel"
        internal const val SEARCH_RESULTS_PER_PAGE = 25
        private val COVER_ATTRS = listOf("data-src", "data-original", "data-flickity-lazyload", "src")
        private const val DETAIL_COVER_SELECTOR =
            "img[data-src*=/covers/], img[data-src*=/fictioncovers/], " +
                "img[data-original*=/covers/], img[data-original*=/fictioncovers/], " +
                "img[data-flickity-lazyload*=/covers/], img[data-flickity-lazyload*=/fictioncovers/], " +
                "img[src*=/covers/], img[src*=/fictioncovers/]"

        // Offered language -> LibGen `lang:` code (ISO 639-2/B, the bibliographic
        // three-letter form the catalogue uses).
        private val LANGUAGE_CODES = mapOf(
            Language.EN to "eng", Language.ES to "spa", Language.PT to "por",
            Language.FR to "fre", Language.DE to "ger", Language.IT to "ita",
            Language.NL to "dut", Language.RU to "rus", Language.UK to "ukr",
            Language.PL to "pol", Language.CS to "cze", Language.RO to "rum",
            Language.EL to "gre", Language.TR to "tur", Language.AR to "ara",
            Language.HE to "heb", Language.HI to "hin", Language.BN to "ben",
            Language.ZH to "chi", Language.JA to "jpn", Language.KO to "kor",
            Language.VI to "vie", Language.TH to "tha", Language.ID to "ind",
            Language.SV to "swe", Language.NO to "nor", Language.DA to "dan",
            Language.FI to "fin", Language.HU to "hun", Language.FA to "fas",
        )

        private val DEFAULT_MIRRORS = listOf(
            "https://libgen.bz",
            "https://libgen.la",
            "https://libgen.li",
            "https://libgen.gl",
            "https://libgen.vg",
        )
    }
}
