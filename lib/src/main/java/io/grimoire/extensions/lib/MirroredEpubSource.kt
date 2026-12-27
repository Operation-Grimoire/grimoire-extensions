package io.grimoire.extensions.lib

import io.grimoire.api.model.pref.ConfigValidationResult
import io.grimoire.api.model.pref.PrefValue
import io.grimoire.api.model.pref.SourcePreference
import io.grimoire.api.network.CloudflareException
import io.grimoire.api.source.epub.EpubSource
import io.grimoire.api.source.feature.ConfigurableSource
import io.grimoire.api.source.feature.MultiHostSource
import io.grimoire.api.source.http.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Rotate complete operations, never individual requests carrying a mirror's download key. */
abstract class MirroredEpubSource(private val defaults: List<String>) :
    HttpSource(), MultiHostSource, ConfigurableSource, EpubSource {

    private data class Route(val preferred: String?, val active: String)

    @Volatile
    private var clock: () -> Long = System::currentTimeMillis

    internal constructor(defaults: List<String>, clock: () -> Long) : this(defaults) {
        this.clock = clock
    }

    @Volatile
    private var route = Route(null, defaults.first())
    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    // Derive from HttpSource.client so the shared connection pool, cookie jar,
    // and platform interceptors stay intact while dead mirrors fail over fast.
    internal val mirrorClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    override val hosts get() = (listOfNotNull(route.preferred) + defaults).distinct()
    override val activeHost get() = route.active
    override val baseUrl get() = activeHost

    private fun origin(raw: String): String {
        val value = raw.trim()
        // Keep accepting bare domains saved by older versions of LibGen.
        val url = (if ("://" in value) value else "https://$value").toHttpUrlOrNull()
        require(url != null && url.username.isEmpty() && url.password.isEmpty() &&
            url.encodedPath.trim('/').isEmpty() && url.query == null && url.fragment == null &&
            !value.startsWith('/') && '\\' !in value
        ) { "Enter an HTTP or HTTPS mirror origin without credentials, path, query or fragment." }
        return url.toString().trimEnd('/')
    }

    @Synchronized
    override fun setActiveHost(host: String) {
        route = route.copy(active = if (host.isBlank()) hosts.first() else origin(host))
    }

    override fun getPreferences() = listOf(
        SourcePreference.EditText(
            "base_url", "Mirror URL",
            "Optional trusted HTTP or HTTPS origin to try first. Leave blank for automatic selection.",
        ),
    )

    @Synchronized
    override fun setPreferences(values: Map<String, PrefValue>) {
        val preferred = (values["base_url"] as? PrefValue.Str)?.value?.takeUnless { it.isBlank() }?.let(::origin)
        if (preferred != route.preferred) route = Route(preferred, preferred ?: defaults.first())
    }

    protected abstract fun checkMirror(host: String)

    override suspend fun validateConfiguration() = withContext(Dispatchers.IO) {
        val host = route.preferred ?: activeHost
        try {
            checkMirror(host)
            ConfigValidationResult(true, "Reached $name at $host.")
        } catch (e: IOException) {
            ConfigValidationResult(false, "Could not verify $host. ${e.message}")
        }
    }

    protected class ActionRequired(message: String) : IOException(message)
    protected class ContentFailure(message: String, val mirrorLevel: Boolean = false) : IOException(message)

    protected suspend fun <T> onMirror(operation: (String) -> T): T = withContext(Dispatchers.IO) {
        val start = route
        val now = clock()
        val ordered = (listOfNotNull(start.active, start.preferred) + defaults).distinct()
        val (cooled, ready) = ordered.partition { host ->
            val key = mirrorKey(host)
            val until = cooldownUntil[key] ?: return@partition false
            if (until > now) {
                true
            } else {
                cooldownUntil.remove(key, until)
                false
            }
        }
        var lastOutage: IOException? = null
        val outages = mutableListOf<String>()
        val suppressedOutages = mutableListOf<IOException>()
        var contentFailure: ContentFailure? = null
        for (host in ready + cooled) {
            ensureActive()
            try {
                val result = operation(host)
                cooldownUntil.remove(mirrorKey(host))
                remember(start, host)
                return@withContext result
            } catch (e: IOException) {
                // A challenged fallback must not displace or cool down any origin.
                if (e is CloudflareException || e is ActionRequired) throw e
                if (e is ContentFailure) {
                    if (contentFailure == null || (contentFailure.mirrorLevel && !e.mirrorLevel)) {
                        contentFailure = e
                    }
                } else {
                    cooldownUntil[mirrorKey(host)] = clock() + MIRROR_COOLDOWN_MS
                    lastOutage = e
                    suppressedOutages += e
                    val label = host.toHttpUrlOrNull()?.host ?: host
                    val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    outages += "$label: $reason"
                }
            }
        }
        contentFailure?.let { failure ->
            if (outages.isNotEmpty()) {
                if (failure.mirrorLevel) {
                    throw ContentFailure(
                        "${failure.message} Fallback mirrors unavailable: ${outages.joinToString("; ")}.",
                        mirrorLevel = true,
                    ).apply { suppressedOutages.forEach(::addSuppressed) }
                }
                suppressedOutages.forEach(failure::addSuppressed)
            }
            throw failure
        }
        throw IOException("$name mirrors unavailable. Check Source Settings. ${lastOutage?.message}", lastOutage)
    }

    private fun mirrorKey(host: String): String = host.trimEnd('/').lowercase()

    @Synchronized
    private fun remember(start: Route, host: String) {
        if (route === start && host != start.active) route = start.copy(active = host)
    }

    protected fun resolve(base: String, href: String): String? =
        href.trim().takeIf { it.isNotEmpty() && !it.startsWith('#') }
            ?.let { base.toHttpUrl().resolve(it) }?.toString()

    protected fun Element.imageUrl(base: String): String? =
        listOf("data-src", "data-original", "data-flickity-lazyload", "src")
            .firstNotNullOfOrNull { attr(it).takeUnless { src -> "blank.png" in src }?.let { src -> resolve(base, src) } }

    private fun Response.hasChallengeCookie(): Boolean =
        headers("Set-Cookie").any { header ->
            val trimmed = header.trimStart()
            trimmed.startsWith("__diamwall=", ignoreCase = true) &&
                trimmed.substringAfter('=').substringBefore(';').isNotEmpty()
        }

    protected fun fetch(url: String, referer: String? = null): Response {
        val request = GET(url).newBuilder().apply {
            // Do not send a gateway query or signed interstitial URL to another origin.
            if (referer != null && referer.toHttpUrl().resolve("/") == url.toHttpUrl().resolve("/")) {
                header("Referer", referer)
            }
        }.build()
        val response = mirrorClient.newCall(request).execute()
        try {
            val path = response.request.url.encodedPath
            val hasChallengeCookie = response.hasChallengeCookie()
            val isHeaderChallenge = response.header("cf-mitigated").equals("challenge", true) ||
                response.code == 517 ||
                (!response.isSuccessful && hasChallengeCookie)
            val sample = if (isHeaderChallenge || response.peekBody(2).string() == "PK") {
                ""
            } else {
                response.peekBody(32768).string().lowercase()
            }
            when {
                isHeaderChallenge ||
                    (hasChallengeCookie && sample.contains("diamwall")) ||
                    sample.contains("checking your browser") || sample.contains("<title>just a moment") ||
                    sample.contains("cf-chl-") || sample.contains("<title>captcha") ||
                    sample.contains("cf-turnstile") || sample.contains("<center>diamwall") ->
                    throw CloudflareException(
                        response.request.url.toString(),
                        "Browser check required. Open $name in the source browser.",
                    )
                response.code == 401 || path.trim('/') == "login" ->
                    throw ActionRequired("Sign in to $name in the source browser.")
                response.code == 429 -> throw ActionRequired("$name rate limit reached. Try again later.")
                !response.isSuccessful -> throw IOException("HTTP ${response.code} from ${response.request.url.host}")
                sample.contains("welcome to nginx!") || sample.contains("this domain has been seized") ||
                    sample.contains("<title>access denied") -> throw IOException("Mirror blocked or unavailable.")
            }
            return response
        } catch (e: Throwable) {
            response.close()
            throw e
        }
    }

    protected fun page(url: String, referer: String? = null): Document = fetch(url, referer).use {
        Jsoup.parse(it.body!!.string(), it.request.url.toString())
    }

    protected fun epub(response: Response): ByteArray {
        val type = response.header("Content-Type").orEmpty().lowercase()
        if ("html" in type || "json" in type || "pdf" in type ||
            response.peekBody(4).string() != "PK\u0003\u0004"
        ) throw ContentFailure("Invalid EPUB. The mirror did not return a ZIP file.")

        // A truncated response can still have a correct local header. Look for
        // the end-of-central-directory record before handing bytes to the host.
        val bytes = response.body!!.bytes()
        val last = bytes.size - 22
        val complete = (last downTo maxOf(0, last - 65535)).any { i ->
            bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() &&
                bytes[i + 2] == 5.toByte() && bytes[i + 3] == 6.toByte() &&
                i + (bytes[i + 20].toInt() and 255) + ((bytes[i + 21].toInt() and 255) shl 8) == last
        }
        if (!complete) throw ContentFailure("Incomplete EPUB download. Try again.")
        return bytes
    }

    companion object {
        internal const val MIRROR_COOLDOWN_MS = 90_000L
        internal const val CONNECT_TIMEOUT_SECONDS = 10L
    }
}
