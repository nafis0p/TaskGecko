package app.browseragent.llm

import app.browseragent.data.Provider
import app.browseragent.data.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

data class EmbeddingResult(val vectors: List<FloatArray>, val via: String)

/** True when a provider has the fields needed to try its embedding model. */
fun providerHasEmbedding(p: Provider): Boolean =
    p.name.isNotBlank() && p.baseUrl.isNotBlank() && p.embeddingModel.isNotBlank()

/** True when a provider with an embedding model can be used (local Ollama does not need an API key). */
fun providerReadyForEmbedding(p: Provider): Boolean =
    providerHasEmbedding(p) && (p.apiKey.isNotBlank() || isLocalEndpoint(p))

fun embeddingReadyProviders(providers: List<Provider>): List<Provider> =
    providers.filter { providerReadyForEmbedding(it) }

/** Short "Provider/model, Provider/model" list shown in the RAG dialog. */
fun embeddingRouteSummary(providers: List<Provider>): String =
    embeddingReadyProviders(providers).joinToString(", ") { routeVia(it) }

private fun routeVia(p: Provider): String = p.name.trim() + "/" + p.embeddingModel.trim()

private val localEndpoint = Regex(
    "://(localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0|10\\.0\\.2\\.2|10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|" +
        "192\\.168\\.\\d{1,3}\\.\\d{1,3}|172\\.(?:1[6-9]|2\\d|3[01])\\.\\d{1,3}\\.\\d{1,3}|\\[::1\\])" +
        "(?::\\d+)?(?:/|$)",
)

private fun isLocalEndpoint(p: Provider): Boolean {
    val base = p.baseUrl.trim().lowercase()
    val name = p.name.lowercase()
    return base.contains(":11434") || localEndpoint.containsMatchIn(base) || name.contains("ollama")
}

private class HttpReply(
    val code: Int = 0,
    val body: String = "",
    val retryAfter: String? = null,
    val network: Boolean = false,
)

private const val BATCH_MAX_TEXTS = 16
private const val BATCH_MAX_CHARS = 16_000
private const val GEMINI_BATCH_TEXTS = 8
private const val GEMINI_BATCH_CHARS = 8_000
private const val MAX_RETRIES = 2

/**
 * Calls the embedding endpoint of the providers that have an embedding model set in Settings.
 * Providers are tried in order, batches are size-limited, busy/network errors retry briefly and
 * the next provider is used when one fails. Works with OpenAI-compatible /embeddings, Google
 * Gemini batchEmbedContents and local Ollama (/v1/embeddings or /api/embed).
 */
class EmbeddingClient(private val store: Store, client: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    // Embedding calls should fail over quickly (for example in Auto mode) instead of waiting as
    // long as a chat reply. The client shares the connection pool and dispatcher of the app's client.
    private val http: OkHttpClient = runCatching {
        client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }.getOrDefault(client)

    suspend fun hasReadyProvider(): Boolean = embeddingReadyProviders(store.providers).isNotEmpty()

    suspend fun embed(texts: List<String>, preferVia: String? = null): EmbeddingResult = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext EmbeddingResult(emptyList(), "")
        val available = embeddingReadyProviders(store.providers)
        if (available.isEmpty()) {
            throw LlmException(
                "Vector search needs an embedding model. Add one in Settings > AI settings > " +
                    "Providers & models (Embedding model) and save.",
            )
        }
        // An existing vector index and the question must use the same provider/model. Prefer the
        // route that built the index, and let the caller rebuild it when another route is used.
        val preferred = preferVia?.trim().orEmpty()
        val providers = if (preferred.isEmpty()) {
            available
        } else {
            available.sortedBy { if (routeVia(it) == preferred) 0 else 1 }
        }
        val batches = batchTexts(texts)
        val attempts = ArrayList<String>()
        for (p in providers) {
            val pname = p.name.trim()
            val model = p.embeddingModel.trim()
            val via = routeVia(p)
            var failure: String? = null
            val all = ArrayList<FloatArray>(texts.size)
            for (batch in batches) {
                val got = try {
                    embedProvider(p, batch)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LlmException) {
                    failure = e.message ?: "embedding request failed"
                    break
                } catch (e: Exception) {
                    failure = e.message ?: e.toString()
                    break
                }
                if (got.size != batch.size) {
                    failure = "returned ${got.size} embeddings for ${batch.size} texts"
                    break
                }
                all.addAll(got)
            }
            if (failure == null && all.size == texts.size) {
                val dim = all.firstOrNull()?.size ?: 0
                if (dim <= 0) {
                    attempts.add(pname + ": empty embeddings")
                } else {
                    return@withContext EmbeddingResult(all, via)
                }
            } else {
                attempts.add(pname + ": " + (failure ?: "incomplete embeddings"))
            }
        }
        throw LlmException("Embedding failed. " + attempts.joinToString("; "))
    }

    /** Tests every provider that has an embedding model and reports dimensions or a clear error. */
    suspend fun test(providers: List<Provider>): String = withContext(Dispatchers.IO) {
        val configured = providers.filter { providerHasEmbedding(it) }
        if (configured.isEmpty()) {
            return@withContext "No embedding model is set. Add an embedding model name to a provider and Save first."
        }
        val lines = ArrayList<String>()
        for (p in configured) {
            val name = p.name.trim().ifBlank { "Provider" }
            val model = p.embeddingModel.trim()
            if (p.baseUrl.isBlank()) {
                lines.add(name + "/" + model + ": missing Base URL")
                continue
            }
            if (p.apiKey.isBlank() && !isLocalEndpoint(p)) {
                lines.add(name + "/" + model + ": missing API key")
                continue
            }
            try {
                val vec = embedProvider(p, listOf("Browser Agent embedding test."))
                val dim = vec.firstOrNull()?.size ?: 0
                if (dim <= 0) {
                    lines.add(name + "/" + model + ": returned an empty vector")
                } else {
                    lines.add(name + "/" + model + ": OK (" + dim + " dimensions)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lines.add(name + "/" + model + ": " + (e.message ?: "failed").take(200))
            }
        }
        lines.joinToString("\n")
    }

    private fun batchTexts(
        texts: List<String>,
        maxTexts: Int = BATCH_MAX_TEXTS,
        maxChars: Int = BATCH_MAX_CHARS,
    ): List<List<String>> {
        val out = ArrayList<List<String>>()
        val current = ArrayList<String>()
        var chars = 0
        for (raw in texts) {
            val text = raw.trim().ifEmpty { " " }
            val len = text.length.coerceAtMost(maxChars)
            if (current.isNotEmpty() && (current.size >= maxTexts || chars + len > maxChars)) {
                out.add(current.toList())
                current.clear()
                chars = 0
            }
            current.add(text)
            chars += len
        }
        if (current.isNotEmpty()) out.add(current.toList())
        return out
    }

    private suspend fun embedProvider(p: Provider, texts: List<String>): List<FloatArray> {
        val rawBase = p.baseUrl.trim().trimEnd('/')
        val model = p.embeddingModel.trim().removePrefix("models/")
        if (isGemini(rawBase)) return geminiEmbed(p, rawBase, model, texts)
        if (rawBase.endsWith("/embeddings", ignoreCase = true)) {
            return openAiEmbed(p, rawBase, model, texts)
        }
        val base = rawBase.removeSuffix("/v1beta").removeSuffix("/v1")

        val candidates = ArrayList<Pair<String, String>>()
        if (isOllamaLike(p, base)) {
            val ollamaBase = rawBase
            if (ollamaBase.endsWith("/api")) {
                candidates.add((ollamaBase + "/embed") to "ollama")
            } else if (ollamaBase.endsWith("/v1")) {
                candidates.add((ollamaBase + "/embeddings") to "openai")
                candidates.add((base + "/api/embed") to "ollama")
            } else {
                candidates.add((ollamaBase + "/v1/embeddings") to "openai")
                candidates.add((ollamaBase + "/api/embed") to "ollama")
            }
        } else if (rawBase.endsWith("/v1beta") && !rawBase.contains("/openai")) {
            candidates.add((base + "/v1/embeddings") to "openai")
        } else {
            candidates.add((rawBase + "/embeddings") to "openai")
        }

        var lastError: LlmException? = null
        for ((index, candidate) in candidates.withIndex()) {
            val url = candidate.first
            val style = candidate.second
            try {
                return if (style == "ollama") {
                    ollamaEmbed(p, url, model, texts)
                } else {
                    openAiEmbed(p, url, model, texts)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LlmException) {
                lastError = e
                val msg = e.message.orEmpty()
                val retryNext = index < candidates.size - 1 &&
                    (msg.contains("HTTP 404") || msg.contains("HTTP 405"))
                if (!retryNext) throw e
            }
        }
        throw lastError ?: LlmException(p.name + ": embedding request failed")
    }

    /** Google's Gemini API can embed through both the preset OpenAI URL and the native URL. */
    private fun isGemini(base: String): Boolean =
        base.contains("googleapis.com", ignoreCase = true) ||
            base.contains("generativelanguage", ignoreCase = true)

    private fun isOllamaLike(p: Provider, base: String): Boolean {
        val b = base.lowercase()
        val n = p.name.lowercase()
        return b.contains("ollama") || b.contains(":11434") || n.contains("ollama")
    }

    private suspend fun openAiEmbed(
        p: Provider,
        url: String,
        model: String,
        texts: List<String>,
    ): List<FloatArray> {
        val arrayInput = buildJsonArray { for (t in texts) add(JsonPrimitive(t)) }
        val reply = openAiRequest(p, url, model, arrayInput)
        if (reply.code in 200..299) return parseOpenAiEmbeddings(reply.body, texts.size, p)
        if ((reply.code == 400 || reply.code == 422) && looksLikeInputProblem(reply.body)) {
            // Some OpenAI-compatible servers only accept a single string as "input".
            val out = ArrayList<FloatArray>()
            for (text in texts) {
                val one = openAiRequest(p, url, model, JsonPrimitive(text))
                if (one.code !in 200..299) throw httpError(one, p)
                out.addAll(parseOpenAiEmbeddings(one.body, 1, p))
            }
            return out
        }
        throw httpError(reply, p)
    }

    private suspend fun openAiRequest(
        p: Provider,
        url: String,
        model: String,
        input: JsonElement,
    ): HttpReply {
        val body = buildJsonObject {
            put("model", model)
            put("input", input)
        }.toString()
        val headers = ArrayList<Pair<String, String>>()
        headers.add("Content-Type" to "application/json")
        if (p.apiKey.isNotBlank()) headers.add("Authorization" to "Bearer " + p.apiKey.trim())
        return postJson(url, headers, body)
    }

    private suspend fun ollamaEmbed(
        p: Provider,
        url: String,
        model: String,
        texts: List<String>,
    ): List<FloatArray> {
        val body = buildJsonObject {
            put("model", model)
            putJsonArray("input") { for (t in texts) add(JsonPrimitive(t)) }
        }.toString()
        val headers = ArrayList<Pair<String, String>>()
        headers.add("Content-Type" to "application/json")
        if (p.apiKey.isNotBlank()) headers.add("Authorization" to "Bearer " + p.apiKey.trim())
        val reply = postJson(url, headers, body)
        if (reply.code !in 200..299) throw httpError(reply, p)
        val root = parseObject(reply.body)
            ?: throw LlmException(p.name + ": embedding API returned invalid JSON")
        checkEmbeddingError(root, p)
        val arr = root["embeddings"] as? JsonArray
        if (arr != null && arr.size == texts.size) {
            return arr.map { vectorOf(it) ?: throw LlmException(p.name + ": embedding vector is empty or invalid") }
        }
        val single = root["embedding"]
        if (single != null && texts.size == 1) {
            return listOf(vectorOf(single) ?: throw LlmException(p.name + ": embedding vector is empty or invalid"))
        }
        val data = root["data"] as? JsonArray
        if (data != null && data.size == texts.size) {
            return data.map { item ->
                val o = item as? JsonObject ?: throw LlmException(p.name + ": unexpected embedding response")
                vectorOf(o["embedding"]) ?: throw LlmException(p.name + ": embedding vector is empty or invalid")
            }
        }
        throw LlmException(p.name + ": unexpected embedding response from Ollama")
    }

    private suspend fun geminiEmbed(
        p: Provider,
        base: String,
        model: String,
        texts: List<String>,
    ): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        for (batch in batchTexts(texts, GEMINI_BATCH_TEXTS, GEMINI_BATCH_CHARS)) {
            out.addAll(geminiEmbedBatch(p, base, model, batch))
        }
        return out
    }

    private suspend fun geminiEmbedBatch(
        p: Provider,
        base: String,
        model: String,
        texts: List<String>,
    ): List<FloatArray> {
        var rootUrl = base.trimEnd('/')
        if (rootUrl.endsWith("/openai")) rootUrl = rootUrl.removeSuffix("/openai")
        if (!rootUrl.endsWith("/v1beta") && !rootUrl.endsWith("/v1")) rootUrl += "/v1beta"
        val url = rootUrl + "/models/" + model + ":batchEmbedContents"
        val body = buildJsonObject {
            putJsonArray("requests") {
                for (text in texts) {
                    addJsonObjectLike(text, model)
                }
            }
        }.toString()
        val headers = ArrayList<Pair<String, String>>()
        headers.add("Content-Type" to "application/json")
        if (p.apiKey.isNotBlank()) headers.add("x-goog-api-key" to p.apiKey.trim())
        val reply = postJson(url, headers, body)
        if (reply.code !in 200..299) throw httpError(reply, p)
        val root = parseObject(reply.body)
            ?: throw LlmException(p.name + ": Gemini embedding API returned invalid JSON")
        checkEmbeddingError(root, p)
        val arr = root["embeddings"] as? JsonArray
        if (arr != null && arr.size == texts.size) {
            val out = ArrayList<FloatArray>()
            for (el in arr) {
                val o = el as? JsonObject ?: throw LlmException(p.name + ": unexpected Gemini embedding response")
                val vec = vectorOf(o["values"])
                    ?: throw LlmException(p.name + ": Gemini returned an empty or invalid embedding")
                out.add(vec)
            }
            return out
        }
        val single = (root["embedding"] as? JsonObject)?.get("values")
        if (single != null && texts.size == 1) {
            return listOf(vectorOf(single) ?: throw LlmException(p.name + ": Gemini returned an empty embedding"))
        }
        throw LlmException(p.name + ": Gemini response did not contain embeddings")
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addJsonObjectLike(text: String, model: String) {
        add(buildJsonObject {
            put("model", "models/" + model)
            putJsonObject("content") {
                putJsonArray("parts") {
                    add(buildJsonObject { put("text", text) })
                }
            }
        })
    }

    private fun parseOpenAiEmbeddings(body: String, expected: Int, p: Provider): List<FloatArray> {
        val root = parseObject(body)
            ?: throw LlmException(p.name + ": embedding API returned invalid JSON")
        checkEmbeddingError(root, p)
        val data = root["data"] as? JsonArray
        if (data != null) {
            val ordered = data.mapIndexed { i, item ->
                val o = item as? JsonObject ?: throw LlmException(p.name + ": unexpected embedding item")
                val index = (o["index"] as? JsonPrimitive)?.intOrNull ?: i
                Pair(index, o)
            }.sortedBy { it.first }
            if (ordered.size != expected) {
                throw LlmException(p.name + ": returned " + ordered.size + " embeddings for " + expected + " texts")
            }
            return ordered.map { (_, o) ->
                vectorOf(o["embedding"])
                    ?: throw LlmException(p.name + ": embedding vector is empty or invalid")
            }
        }
        val embeddings = root["embeddings"] as? JsonArray
        if (embeddings != null && embeddings.size == expected) {
            return embeddings.map { el ->
                val vec = if (el is JsonObject) vectorOf(el["embedding"] ?: el["values"]) else vectorOf(el)
                vec ?: throw LlmException(p.name + ": embedding vector is empty or invalid")
            }
        }
        throw LlmException(p.name + ": response did not contain embeddings")
    }

    private fun checkEmbeddingError(root: JsonObject, p: Provider) {
        val error = root["error"] ?: return
        val msg = when (error) {
            is JsonPrimitive -> error.contentOrNull
            is JsonObject -> (error["message"] as? JsonPrimitive)?.contentOrNull ?: error.toString()
            else -> error.toString()
        }
        if (!msg.isNullOrBlank() && msg != "null") {
            throw LlmException(p.name + ": " + msg.take(240))
        }
    }

    private fun vectorOf(element: JsonElement?): FloatArray? {
        val arr = element as? JsonArray ?: return null
        if (arr.isEmpty()) return null
        val out = FloatArray(arr.size)
        for (i in arr.indices) {
            val primitive = arr[i] as? JsonPrimitive ?: return null
            val value = primitive.doubleOrNull ?: primitive.contentOrNull?.toDoubleOrNull() ?: return null
            if (!value.isFinite()) return null
            out[i] = value.toFloat()
        }
        return out
    }

    private fun parseObject(body: String): JsonObject? = try {
        json.parseToJsonElement(body) as? JsonObject
    } catch (e: Exception) {
        null
    }

    private fun looksLikeInputProblem(body: String): Boolean {
        val e = body.lowercase()
        return e.contains("input") || e.contains("array") || e.contains("list") ||
            e.contains("string") || e.contains("batch")
    }

    private fun httpError(reply: HttpReply, p: Provider): LlmException {
        if (reply.network) {
            return LlmException(p.name + ": network error while calling the embedding API")
        }
        val msg = errorHint(reply.body)
        val suffix = if (msg.isNotBlank()) " (" + msg.take(200) + ")" else ""
        return LlmException(p.name + ": embeddings HTTP " + reply.code + suffix)
    }

    private fun errorHint(body: String): String {
        val parsed = parseObject(body)
        val error = parsed?.get("error")
        val msg = when (error) {
            is JsonPrimitive -> error.contentOrNull
            is JsonObject -> (error["message"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }
        if (!msg.isNullOrBlank()) return msg
        return body.replace(Regex("\\s+"), " ").trim().take(220)
    }

    private suspend fun postJson(
        url: String,
        headers: List<Pair<String, String>>,
        body: String,
    ): HttpReply {
        var last: HttpReply? = null
        for (attempt in 0..MAX_RETRIES) {
            currentCoroutineContext().ensureActive()
            val request = Request.Builder()
                .url(url)
                .post(body.toRequestBody("application/json".toMediaType()))
                .apply { for ((k, v) in headers) header(k, v) }
                .build()
            val reply = try {
                http.newCall(request).execute().use { res ->
                    val text = try {
                        res.body?.string().orEmpty()
                    } catch (e: IOException) {
                        ""
                    }
                    HttpReply(res.code, text, res.header("Retry-After"))
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                HttpReply(network = true)
            }
            last = reply
            val busy = reply.network || reply.code == 429 || reply.code in 500..599
            if (!busy || attempt >= MAX_RETRIES) return reply
            val waitMs = if (reply.code == 429) {
                val secs = (reply.retryAfter?.toDoubleOrNull() ?: 1.5).coerceIn(0.2, 5.0)
                (secs * 1000).toLong()
            } else {
                700L * (attempt + 1) * (attempt + 1)
            }
            delay(waitMs)
        }
        return last ?: HttpReply(network = true)
    }
}
