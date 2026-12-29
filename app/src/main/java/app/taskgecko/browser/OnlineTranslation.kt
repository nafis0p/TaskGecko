package app.taskgecko.browser

import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Fallback translation used when GeckoView's on-device Bergamot engine is not supported on the
 * phone. The page's visible text is collected by the content script and translated in small line
 * batches through Google Translate's public JSON endpoint (no API key). This sends page text to
 * Google, so it is only used after the user explicitly taps Translate in the fallback dialog.
 */
object OnlineTranslation {
    data class Language(val code: String, val label: String)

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
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    private fun translateBatch(text: String, from: String, to: String): String {
        val url = "https://translate.googleapis.com/translate_a/single" +
            "?client=gtx&sl=" + URLEncoder.encode(from, "UTF-8") +
            "&tl=" + URLEncoder.encode(to, "UTF-8") +
            "&dt=t&q=" + URLEncoder.encode(text, "UTF-8")
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "TaskGecko/2.0")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Translation service answered HTTP " + resp.code)
            }
            val root = json.parseToJsonElement(body).jsonArray
            val segments = root.firstOrNull()?.jsonArray
                ?: throw IOException("Unexpected translation reply")
            val out = StringBuilder()
            for (seg in segments) {
                val part = (seg.jsonArray.firstOrNull() as? JsonPrimitive)?.contentOrNull.orEmpty()
                out.append(part)
            }
            return out.toString()
        }
    }

    /**
     * Translates lines while preserving their count and order so the content script can put each
     * translated line back into the matching text node.
     */
    suspend fun translate(text: String, from: String, to: String): String =
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            val lines = text.split('\n')
            val chunks = ArrayList<String>()
            val current = StringBuilder()
            for (line in lines) {
                val candidate = if (current.isEmpty()) line else current.toString() + "\n" + line
                if (candidate.length > 3200 && current.isNotEmpty()) {
                    chunks.add(current.toString())
                    current.setLength(0)
                    current.append(line)
                } else {
                    current.setLength(0)
                    current.append(candidate)
                }
                if (chunks.size >= 16) break
            }
            if (current.isNotEmpty() && chunks.size < 16) chunks.add(current.toString())
            val result = ArrayList<String>()
            for (chunk in chunks) {
                result.add(translateBatch(chunk, from, to))
            }
            result.joinToString("\n")
        }
}
