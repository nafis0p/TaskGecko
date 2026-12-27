package app.browseragent.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** The newest GitHub release of Browser Agent. */
data class ReleaseInfo(
    val tag: String,
    val pageUrl: String,
    val apkUrl: String?,
)

/** The outcome of checking GitHub for a new release, with a reason the caller can show. */
internal sealed interface UpdateLookup {
    data class Found(val release: ReleaseInfo) : UpdateLookup
    data class Failed(val message: String) : UpdateLookup
}

/** Shared GitHub release lookup for the About page and the startup update notification. */
internal object Updates {
    private const val REPO = "nafis0p/browser-agent"
    private const val RELEASES_URL = "https://github.com/$REPO/releases/latest"
    private const val API_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val ATOM_URL = "https://github.com/$REPO/releases.atom"
    private const val EXPANDED_ASSETS_URL = "https://github.com/$REPO/releases/expanded_assets/"
    private const val USER_AGENT = "BrowserAgent-Android"

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** The installed version name and build code. */
    fun appVersion(ctx: Context): Pair<String, Long> {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.getPackageInfo(
                    ctx.packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            }
            val name = info.versionName?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown"
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            name to code
        } catch (e: Exception) {
            "unknown" to 0L
        }
    }

    private fun versionParts(version: String): List<Int>? {
        val cleaned = version.trim().removePrefix("v").removePrefix("V")
        val m = Regex("^(\\d+(?:\\.\\d+)*)").find(cleaned) ?: return null
        return m.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }.ifEmpty { null }
    }

    /** True if latest is newer, false if the same/older, null if either is not a numeric version. */
    fun isNewerVersion(latest: String, installed: String): Boolean? {
        val a = versionParts(latest) ?: return null
        val b = versionParts(installed) ?: return null
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** A tag with a leading v, for showing in a notification ("v2.6.0"). */
    fun versionLabel(tag: String): String {
        val t = tag.trim()
        return when {
            t.isEmpty() -> "a new version"
            t.startsWith("v", ignoreCase = true) -> "v" + t.drop(1)
            else -> "v$t"
        }
    }

    /** Blocking network call: fetch the latest published release, falling back to the GitHub site. */
    fun fetchLatestRelease(): ReleaseInfo? =
        (fetchLatestReleaseResult() as? UpdateLookup.Found)?.release

    /**
     * Tries GitHub's JSON API, the release page and the Atom feed in turn. The API is
     * rate-limited for unauthenticated requests, and some networks block api.github.com while
     * github.com works, so a failure of one source does not mean the phone is offline.
     */
    fun fetchLatestReleaseResult(): UpdateLookup {
        val results = listOf(
            attempt { apiRelease() },
            attempt { webRelease() },
            attempt { atomRelease() },
        )
        for (result in results) {
            if (result is SourceResult.Ok) return UpdateLookup.Found(result.release)
        }

        val networkErrors = results.filterIsInstance<SourceResult.NetworkError>()
        val statuses = results.mapNotNull { (it as? SourceResult.HttpError)?.status }
        val rateLimited = statuses.any { it == 403 || it == 429 }
        val serverError = statuses.firstOrNull { it >= 500 }
        val otherError = statuses.firstOrNull { it !in 200..299 && it != 403 && it != 429 && it < 500 }
        val message = when {
            networkErrors.size == results.size ->
                "Could not reach GitHub. Check your internet connection and try again."
            rateLimited ->
                "GitHub is limiting update checks right now. Try again in a little while."
            serverError != null ->
                "GitHub is having trouble right now (HTTP $serverError). Try again later."
            otherError != null ->
                "GitHub returned an error while checking for updates (HTTP $otherError). Try again later."
            networkErrors.isNotEmpty() ->
                "Could not reach GitHub. Check your internet connection and try again."
            else ->
                "GitHub's release information could not be read. Try again later."
        }
        return UpdateLookup.Failed(message)
    }

    private data class HttpReply(val status: Int, val body: String, val finalUrl: String)

    private sealed interface SourceResult {
        data class Ok(val release: ReleaseInfo) : SourceResult
        data class HttpError(val status: Int) : SourceResult
        data class NetworkError(val error: Exception) : SourceResult
        data object Unreadable : SourceResult
    }

    private inline fun attempt(block: () -> SourceResult): SourceResult = try {
        block()
    } catch (e: Exception) {
        SourceResult.NetworkError(e)
    }

    private fun get(url: String, accept: String): HttpReply {
        val request = Request.Builder()
            .url(url)
            .header("Accept", accept)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            return HttpReply(resp.code, body, resp.request.url.toString())
        }
    }

    private fun apiRelease(): SourceResult {
        val reply = get(API_URL, "application/vnd.github+json")
        if (reply.status !in 200..299) return SourceResult.HttpError(reply.status)
        val root = try {
            Json.parseToJsonElement(reply.body).jsonObject
        } catch (e: Exception) {
            return SourceResult.Unreadable
        }
        val tag = (root["tag_name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (tag.isEmpty()) return SourceResult.Unreadable
        val page = (root["html_url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            .ifBlank { RELEASES_URL }
        val assets = root["assets"] as? JsonArray
        val apkUrl = assets?.asSequence()
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { asset ->
                val name = (asset["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                name.endsWith(".apk", ignoreCase = true)
            }
            ?.let { (it["browser_download_url"] as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.takeIf { it.isNotEmpty() }
        return SourceResult.Ok(ReleaseInfo(tag, page, apkUrl))
    }

    private val TAG_IN_URL = Regex("/releases/tag/([^/?#]+)")
    private val TAG_LINK_RE = Regex("""releases/tag/([^"?#<>\\\s]+)""")
    private val APK_HREF_RE = Regex(
        """href\s*=\s*["']([^"']+\.apk(?:\?[^"']*)?)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val ATOM_ENTRY_RE = Regex(
        """<entry\b[^>]*>(.*?)</entry>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val ATOM_LINK_RE = Regex(
        """<link\b[^>]*\bhref\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )

    private fun decodeUrlPart(raw: String): String =
        runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)

    private fun encodePathPart(raw: String): String =
        URLEncoder.encode(raw, "UTF-8").replace("+", "%20")

    private fun tagFromUrl(url: String): String? =
        TAG_IN_URL.find(url)?.groupValues?.get(1)?.let(::decodeUrlPart)?.takeIf { it.isNotBlank() }

    private fun absoluteUrl(href: String): String {
        val clean = href.replace("&amp;", "&").trim()
        return when {
            clean.startsWith("http://") || clean.startsWith("https://") -> clean
            clean.startsWith("//") -> "https:$clean"
            clean.startsWith("/") -> "https://github.com$clean"
            else -> "https://github.com/$clean"
        }
    }

    private fun apkFromHtml(html: String): String? =
        APK_HREF_RE.find(html)?.groupValues?.get(1)?.let(::absoluteUrl)

    private fun apkFromExpandedAssets(tag: String): String? = try {
        val reply = get(EXPANDED_ASSETS_URL + encodePathPart(tag), "text/html,application/xhtml+xml")
        if (reply.status in 200..299) apkFromHtml(reply.body) else null
    } catch (e: Exception) {
        null
    }

    private fun webRelease(): SourceResult {
        val reply = get(RELEASES_URL, "text/html,application/xhtml+xml")
        if (reply.status !in 200..299) return SourceResult.HttpError(reply.status)
        val tag = tagFromUrl(reply.finalUrl)
            ?: TAG_LINK_RE.find(reply.body)?.groupValues?.get(1)?.let(::decodeUrlPart)
            ?: return SourceResult.Unreadable
        val page = if (tagFromUrl(reply.finalUrl) != null) {
            reply.finalUrl.substringBefore('?').substringBefore('#')
        } else {
            "https://github.com/$REPO/releases/tag/${encodePathPart(tag)}"
        }
        val apk = apkFromHtml(reply.body) ?: apkFromExpandedAssets(tag)
        return SourceResult.Ok(ReleaseInfo(tag, page, apk))
    }

    private fun atomRelease(): SourceResult {
        val reply = get(ATOM_URL, "application/atom+xml, application/xml, text/xml")
        if (reply.status !in 200..299) return SourceResult.HttpError(reply.status)
        val entry = ATOM_ENTRY_RE.find(reply.body)?.groupValues?.get(1)
            ?: return SourceResult.Unreadable
        val href = ATOM_LINK_RE.find(entry)?.groupValues?.get(1)
            ?.replace("&amp;", "&")
            ?: return SourceResult.Unreadable
        val page = absoluteUrl(href)
        val tag = tagFromUrl(page) ?: return SourceResult.Unreadable
        val apk = apkFromExpandedAssets(tag)
        return SourceResult.Ok(ReleaseInfo(tag, page, apk))
    }
}
