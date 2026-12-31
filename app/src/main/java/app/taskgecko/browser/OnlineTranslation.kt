package app.taskgecko.browser

import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Fallback translation used when GeckoView's on-device Bergamot engine is not supported or the
 * user chooses an online service. The page's visible text is collected by the content script and
 * translated in small line batches. This sends page text to the chosen service, so it is only
 * used after the user explicitly taps Translate.
 */
object OnlineTranslation {
    data class Language(val code: String, val label: String)

    /** The online translation services the user can pick in the Translate dialog. */
    enum class Provider(val id: String, val label: String, val needsKey: Boolean = false) {
        GOOGLE("google", "Google Translate"),
        MICROSOFT("microsoft", "Microsoft Translator", needsKey = true),
        MYMEMORY("mymemory", "MyMemory"),
        MOZHI("mozhi", "Mozhi (Yandex)"),
    }

    val providers: List<Provider> = Provider.entries

    fun provider(id: String?): Provider =
        providers.firstOrNull { it.id == id } ?: Provider.GOOGLE

    /** A failure the user can act on (bad key, quota reached, service error). */
    class TranslationException(message: String) : Exception(message)

    /** "auto" lets the service detect the source language. */
    val fromLanguages: List<Language> = listOf(
        Language("auto", "Detect language"),
        Language("af", "Afrikaans"),
        Language("ar", "Arabic"),
        Language("bn", "Bengali"),
        Language("zh-CN", "Chinese (Simplified)"),
        Language("zh-TW", "Chinese (Traditional)"),
        Language("cs", "Czech"),
        Language("da", "Danish"),
        Language("nl", "Dutch"),
        Language("en", "English"),
        Language("et", "Estonian"),
        Language("fi", "Finnish"),
        Language("fr", "French"),
        Language("de", "German"),
        Language("el", "Greek"),
        Language("he", "Hebrew"),
        Language("hi", "Hindi"),
        Language("hu", "Hungarian"),
        Language("id", "Indonesian"),
        Language("it", "Italian"),
        Language("ja", "Japanese"),
        Language("ko", "Korean"),
        Language("fa", "Persian"),
        Language("pl", "Polish"),
        Language("pt", "Portuguese"),
        Language("ro", "Romanian"),
        Language("ru", "Russian"),
        Language("sr", "Serbian"),
        Language("sk", "Slovak"),
        Language("es", "Spanish"),
        Language("sw", "Swahili"),
        Language("sv", "Swedish"),
        Language("th", "Thai"),
        Language("tr", "Turkish"),
        Language("uk", "Ukrainian"),
        Language("ur", "Urdu"),
        Language("vi", "Vietnamese"),
    )

    val toLanguages: List<Language> = fromLanguages.filter { it.code != "auto" }

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun statusError(provider: Provider, code: Int): TranslationException =
        TranslationException("${provider.label} answered HTTP $code.")

    private fun msCode(code: String): String = when (code.lowercase()) {
        "zh-cn", "zh-hans" -> "zh-Hans"
        "zh-tw", "zh-hant" -> "zh-Hant"
        else -> code
    }

    private fun mozhiCode(code: String): String = when (code.lowercase()) {
        "zh-cn", "zh-tw", "zh-hans", "zh-hant" -> "zh"
        else -> code
    }

    private fun myMemoryCode(code: String): String = when (code.lowercase()) {
        "zh", "zh-hans" -> "zh-CN"
        "zh-hant" -> "zh-TW"
        else -> code
    }

    private fun myMemorySource(from: String, detected: String): String {
        if (from != "auto") return myMemoryCode(from)
        val d = detected.trim()
        if (d.isNotEmpty()) {
            if (fromLanguages.any { it.code.equals(d, ignoreCase = true) }) return myMemoryCode(d)
            val base = d.substringBefore('-').substringBefore('_')
            if (base.equals("zh", ignoreCase = true)) return "zh-CN"
            if (fromLanguages.any { it.code.substringBefore('-').equals(base, ignoreCase = true) }) return base
        }
        return "en"
    }

    private fun translateGoogle(text: String, from: String, to: String): String {
        val p = Provider.GOOGLE
        val url = "https://translate.googleapis.com/translate_a/single" +
            "?client=gtx&sl=" + enc(from) +
            "&tl=" + enc(to) +
            "&dt=t&q=" + enc(text)
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "TaskGecko/2.0")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw statusError(p, resp.code)
            }
            val root = json.parseToJsonElement(body).jsonArray
            val segments = root.firstOrNull()?.jsonArray
                ?: throw TranslationException("Unexpected translation reply from Google Translate.")
            val out = StringBuilder()
            for (seg in segments) {
                val part = (seg.jsonArray.firstOrNull() as? JsonPrimitive)?.contentOrNull.orEmpty()
                out.append(part)
            }
            return out.toString()
        }
    }

    @Volatile
    private var msEdgeToken: String = ""
    @Volatile
    private var msEdgeTokenAt: Long = 0L

    /**
     * The token the Edge browser's own translator uses, which works without an account. Microsoft
     * has changed this endpoint before, so a user-supplied free Azure key is the stable fallback.
     */
    private fun edgeMicrosoftToken(): String? {
        val now = System.currentTimeMillis()
        if (msEdgeToken.isNotBlank() && now - msEdgeTokenAt < 8 * 60_000L) return msEdgeToken
        return runCatching {
            val req = Request.Builder()
                .url("https://edge.microsoft.com/translate/auth")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val token = resp.body?.string().orEmpty().trim()
                if (token.length < 20) null else {
                    msEdgeToken = token
                    msEdgeTokenAt = now
                    token
                }
            }
        }.getOrNull()
    }

    private fun translateMicrosoft(
        text: String,
        from: String,
        to: String,
        key: String,
        region: String,
    ): String {
        val p = Provider.MICROSOFT
        val trimmedKey = key.trim()
        val edgeToken = if (trimmedKey.isEmpty()) edgeMicrosoftToken() else null
        if (trimmedKey.isEmpty() && edgeToken == null) {
            throw TranslationException(
                "Microsoft Translator needs a free Azure Translator key here. Enter one in the " +
                    "Translate dialog to use Microsoft.",
            )
        }
        val base = if (edgeToken != null) "https://api-edge.cognitive.microsofttranslator.com"
        else "https://api.cognitive.microsofttranslator.com"
        val url = StringBuilder(base + "/translate?api-version=3.0")
            .append("&to=").append(enc(msCode(to)))
        if (from != "auto") url.append("&from=").append(enc(msCode(from)))
        val payload = "[{\"Text\":" + org.json.JSONObject.quote(text) + "}]"
        val builder = Request.Builder()
            .url(url.toString())
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("User-Agent", "TaskGecko/2.0")
            .post(payload.toRequestBody("application/json".toMediaType()))
        if (edgeToken != null) {
            builder.header("Authorization", "Bearer " + edgeToken)
        } else {
            builder.header("Ocp-Apim-Subscription-Key", trimmedKey)
            if (region.isNotBlank()) {
                builder.header("Ocp-Apim-Subscription-Region", region.trim())
            }
        }
        http.newCall(builder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = runCatching {
                    json.parseToJsonElement(body).jsonObject["error"]?.jsonObject
                        ?.get("message")?.let { (it as? JsonPrimitive)?.contentOrNull }
                }.getOrNull()
                throw TranslationException(
                    detail?.takeIf { it.isNotBlank() }
                        ?: "${p.label} answered HTTP ${resp.code}.",
                )
            }
            val root = json.parseToJsonElement(body).jsonArray
            val out = StringBuilder()
            for (item in root) {
                val translations = item.jsonObject["translations"]?.jsonArray.orEmpty()
                for (t in translations) {
                    val part = (t.jsonObject["text"] as? JsonPrimitive)?.contentOrNull
                    if (part != null) out.append(part)
                }
            }
            return out.toString()
        }
    }

    private fun translateMyMemory(
        text: String,
        from: String,
        to: String,
        detected: String,
    ): String {
        val p = Provider.MYMEMORY
        val url = "https://api.mymemory.translated.net/get?q=" + enc(text) +
            "&langpair=" + enc(myMemorySource(from, detected)) + "|" + enc(myMemoryCode(to))
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "TaskGecko/2.0")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw statusError(p, resp.code)
            }
            val root = json.parseToJsonElement(body).jsonObject
            val status = root["responseStatus"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                ?.toIntOrNull() ?: resp.code
            val translated = root["responseData"]?.jsonObject
                ?.get("translatedText")?.let { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            val failed = status != 200 ||
                translated.startsWith("MYMEMORY WARNING", ignoreCase = true) ||
                translated.contains("INVALID SOURCE LANGUAGE", ignoreCase = true) ||
                translated.contains("QUERY LENGTH LIMIT", ignoreCase = true)
            if (failed) {
                val msg = translated.ifBlank { "HTTP $status" }
                throw TranslationException("MyMemory: $msg")
            }
            return translated
        }
    }

    private fun translateMozhi(text: String, from: String, to: String): String {
        val p = Provider.MOZHI
        val source = if (from == "auto") "auto" else mozhiCode(from)
        val url = "https://mozhi.aryak.me/api/translate" +
            "?from=" + enc(source) +
            "&to=" + enc(mozhiCode(to)) +
            "&engine=yandex" +
            "&text=" + enc(text)
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "TaskGecko/2.0")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = body.trim().take(160)
                throw TranslationException(
                    if (detail.isNotEmpty()) "${p.label}: $detail"
                    else "${p.label} answered HTTP ${resp.code}.",
                )
            }
            val root = json.parseToJsonElement(body).jsonObject
            return root["translated-text"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                ?: throw TranslationException("Unexpected translation reply from ${p.label}.")
        }
    }

    /** Splits a long single line into pieces no longer than maxChars, keeping spaces. */
    private fun splitLongLine(line: String, maxChars: Int): List<String> {
        if (line.length <= maxChars) return listOf(line)
        val parts = ArrayList<String>()
        var start = 0
        while (start < line.length) {
            var end = minOf(start + maxChars, line.length)
            if (end < line.length) {
                val space = line.lastIndexOf(' ', end)
                if (space > start + maxChars / 2) end = space + 1
            }
            parts.add(line.substring(start, end))
            start = end
        }
        return parts
    }

    /**
     * Translates line by line, batching lines that fit the service's per-request limit, so the
     * content script can put each translated line back into the matching text node.
     */
    private fun translateChunked(
        text: String,
        maxChars: Int,
        maxRequests: Int,
        call: (String) -> String,
    ): String {
        val lines = text.split('\n')
        val out = ArrayList<String>(lines.size)
        val pending = ArrayList<String>()
        var pendingSize = 0
        var requests = 0

        fun flush() {
            if (pending.isEmpty()) return
            if (requests < maxRequests) {
                val joined = pending.joinToString("\n")
                val translated = call(joined)
                requests++
                val parts = translated.split('\n')
                if (parts.size == pending.size) {
                    out.addAll(parts)
                } else if (requests + pending.size <= maxRequests) {
                    // The service changed the line count; translate each line on its own.
                    for (line in pending) {
                        val one = call(line)
                        requests++
                        out.add(one.replace('\n', ' '))
                    }
                } else {
                    out.addAll(parts)
                }
            } else {
                out.addAll(pending)
            }
            pending.clear()
            pendingSize = 0
        }

        for (line in lines) {
            if (line.length > maxChars) {
                flush()
                val translatedParts = ArrayList<String>()
                for (part in splitLongLine(line, maxChars)) {
                    if (requests < maxRequests) {
                        translatedParts.add(call(part).replace('\n', ' '))
                        requests++
                    } else {
                        translatedParts.add(part)
                    }
                }
                val joiner = if (line.any { it.isWhitespace() }) " " else ""
                out.add(translatedParts.filter { it.isNotBlank() }.joinToString(joiner))
                continue
            }
            val add = line.length + if (pending.isEmpty()) 0 else 1
            if (pending.isNotEmpty() && pendingSize + add > maxChars) flush()
            pending.add(line)
            pendingSize += add
        }
        flush()
        return out.joinToString("\n")
    }

    /**
     * Translates lines while preserving their count and order so the content script can put each
     * translated line back into the matching text node.
     */
    suspend fun translate(
        text: String,
        from: String,
        to: String,
        providerId: String = Provider.GOOGLE.id,
        microsoftKey: String = "",
        microsoftRegion: String = "",
        detected: String = "",
    ): String = withContext(kotlinx.coroutines.Dispatchers.IO) {
        val provider = provider(providerId)
        when (provider) {
            Provider.GOOGLE -> translateChunked(text, maxChars = 3200, maxRequests = 16) {
                translateGoogle(it, from, to)
            }
            Provider.MICROSOFT -> translateChunked(text, maxChars = 4000, maxRequests = 16) {
                translateMicrosoft(it, from, to, microsoftKey, microsoftRegion)
            }
            Provider.MYMEMORY -> translateChunked(text, maxChars = 480, maxRequests = 60) {
                translateMyMemory(it, from, to, detected)
            }
            Provider.MOZHI -> translateChunked(text, maxChars = 1500, maxRequests = 20) {
                translateMozhi(it, from, to)
            }
        }
    }
}
