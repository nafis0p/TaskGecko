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
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Online page translation. The page's visible text is collected by the content script and
 * translated in small line batches, sending page text only to the service the user picked and
 * only after the user explicitly taps Translate. Google is the default; Microsoft, MyMemory and
 * Mozhi work without an API key.
 */
object OnlineTranslation {
    data class Language(val code: String, val label: String)

    /** Provider id for Firefox Translations on the phone (not a remote service). */
    const val PROVIDER_ON_DEVICE = "firefox"

    /** The online translation services the user can pick in the Translate dialog. */
    enum class Provider(val id: String, val label: String, val keyOptional: Boolean = false) {
        GOOGLE("google", "Google Translate"),
        MICROSOFT("microsoft", "Microsoft Translator", keyOptional = true),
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
        return "Autodetect"
    }

    private fun translateGoogle(text: String, from: String, to: String): String {
        val p = Provider.GOOGLE
        val url = "https://translate.googleapis.com/translate_a/single" +
            "?client=gtx&sl=" + enc(from) +
            "&tl=" + enc(to) +
            "&dt=t"
        val body = "q=" + enc(text)
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "TaskGecko/2.0")
            .post(body.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType()))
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

    /**
     * Microsoft's free route, the one the Edge browser uses. Microsoft retired the old token
     * endpoint (edge.microsoft.com/translate/auth) in 2026, but this direct endpoint still takes
     * a JSON array of texts without any key or account.
     */
    private fun translateMicrosoftFree(text: String, from: String, to: String): String {
        val p = Provider.MICROSOFT
        val url = StringBuilder("https://edge.microsoft.com/translate/translatetext?to=")
            .append(enc(msCode(to)))
        if (from != "auto") url.append("&from=").append(enc(msCode(from)))
        url.append("&isEnterpriseClient=false")
        val lines = text.split('\n')
        val payload = org.json.JSONArray()
        for (line in lines) payload.put(line)
        val req = Request.Builder()
            .url(url.toString())
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0",
            )
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw TranslationException(
                    "${p.label} answered HTTP ${resp.code}." +
                        if (resp.code == 404 || resp.code == 429) " Try again or pick another service." else "",
                )
            }
            val root = runCatching { json.parseToJsonElement(body).jsonArray }.getOrNull()
                ?: throw TranslationException("Unexpected translation reply from ${p.label}.")
            if (root.size < lines.size) {
                throw TranslationException("${p.label} returned an incomplete translation.")
            }
            val out = ArrayList<String>(lines.size)
            for (i in lines.indices) {
                val item = root[i] as? kotlinx.serialization.json.JsonObject
                    ?: throw TranslationException("Unexpected translation reply from ${p.label}.")
                val translations = item["translations"]?.let { runCatching { it.jsonArray }.getOrNull() }
                val part = translations?.firstOrNull()
                    ?.let { runCatching { it.jsonObject }.getOrNull() }
                    ?.get("text")
                    ?.let { (it as? JsonPrimitive)?.contentOrNull }
                if (part == null) {
                    throw TranslationException("Unexpected translation reply from ${p.label}.")
                }
                out.add(part)
            }
            return out.joinToString("\n")
        }
    }

    private fun translateMicrosoftAzure(
        text: String,
        from: String,
        to: String,
        key: String,
        region: String,
    ): String {
        val p = Provider.MICROSOFT
        val url = StringBuilder("https://api.cognitive.microsofttranslator.com/translate?api-version=3.0")
            .append("&to=").append(enc(msCode(to)))
        if (from != "auto") url.append("&from=").append(enc(msCode(from)))
        val payload = "[{\"Text\":" + org.json.JSONObject.quote(text) + "}]"
        val builder = Request.Builder()
            .url(url.toString())
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("User-Agent", "TaskGecko/2.0")
            .post(payload.toRequestBody("application/json".toMediaType()))
        builder.header("Ocp-Apim-Subscription-Key", key)
        if (region.isNotBlank()) {
            builder.header("Ocp-Apim-Subscription-Region", region)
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

    private fun translateMicrosoft(
        text: String,
        from: String,
        to: String,
        key: String,
        region: String,
    ): String {
        val trimmedKey = key.trim()
        return if (trimmedKey.isEmpty()) {
            translateMicrosoftFree(text, from, to)
        } else {
            translateMicrosoftAzure(text, from, to, trimmedKey, region.trim())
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
