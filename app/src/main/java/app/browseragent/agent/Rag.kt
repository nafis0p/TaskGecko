package app.browseragent.agent

import app.browseragent.llm.EmbeddingClient
import app.browseragent.llm.LlmException
import kotlin.math.ln
import kotlin.math.sqrt

/** The three modes offered by the official Ask AI RAG plugin. */
object RagModes {
    const val AUTO = "auto"
    const val TEXT = "text"
    const val VECTOR = "vector"

    fun normalize(value: String?): String = when (value?.trim()?.lowercase()) {
        TEXT, "normal", "normal_text" -> TEXT
        VECTOR, "rag", "vector_rag" -> VECTOR
        else -> AUTO
    }

    fun label(mode: String): String = when (normalize(mode)) {
        TEXT -> "Normal text search"
        VECTOR -> "Vector search RAG"
        else -> "Auto"
    }
}

/** One piece of a video or PDF that can be embedded and searched. */
data class RagChunk(
    /** Short human location, for example "page 4" or "12:30". */
    val location: String,
    val text: String,
    val page: Int? = null,
    val seconds: Int? = null,
)

data class RagSearchResult(
    val text: String,
    val via: String,
)

/**
 * In-memory vector index for the PDF or video the user is asking about. The chunks and vectors
 * stay only in memory while the app runs; they are never written to disk. The newest few
 * documents are kept so asking several questions about the same document does not embed it
 * again. Indexes are matched to the provider/model route so vectors from different models are
 * never compared with each other.
 */
object RagEngine {
    private const val MAX_CHUNKS = 160
    private const val TOP_K = 5
    private const val MAX_INDEXES = 2

    private class Index(
        val signature: String,
        val via: String,
        val chunks: List<RagChunk>,
        val vectors: List<FloatArray>,
        val truncated: Boolean,
    )

    private val indexes = object : LinkedHashMap<String, Index>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Index>?): Boolean =
            size > MAX_INDEXES
    }

    /** Drops all cached vectors (for example when the chosen PDF/video or providers change). */
    fun clear() {
        synchronized(indexes) { indexes.clear() }
    }

    suspend fun searchPdf(client: EmbeddingClient, doc: PdfDoc, query: String): RagSearchResult {
        if (query.isBlank()) throw LlmException("Give some words to search for.")
        val all = doc.ragChunks()
        if (all.isEmpty()) {
            throw LlmException("This PDF has no selectable text to index for vector search.")
        }
        val truncated = all.size > MAX_CHUNKS
        val chunks = if (truncated) all.take(MAX_CHUNKS) else all
        val signature = signature("pdf", doc.url, doc.title, doc.pageCount, chunks)
        val kindHint = "Use pdf_read with the page number for the full page."
        return search(client, chunks, signature, query, truncated, kindHint)
    }

    suspend fun searchVideo(client: EmbeddingClient, transcript: Transcript, query: String): RagSearchResult {
        if (query.isBlank()) throw LlmException("Give some words to search for.")
        val all = transcript.ragChunks()
        if (all.isEmpty()) {
            throw LlmException("This video has no captions to index for vector search.")
        }
        val truncated = all.size > MAX_CHUNKS
        val chunks = if (truncated) all.take(MAX_CHUNKS) else all
        val signature = signature("video", transcript.url, transcript.title, transcript.duration, chunks)
        val kindHint = "Use video_read from a shown time for the exact words."
        return search(client, chunks, signature, query, truncated, kindHint)
    }

    /** Splits text returned by an MCP connector tool into cited chunks for the shared RAG pipeline. */
    internal fun connectorChunks(citation: String, text: String): List<RagChunk> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        val limit = pdfRagChunkChars(clean.length)
        return splitPdfForRag(clean, limit).mapIndexed { index, piece ->
            RagChunk(citation + " \u00b7 part " + (index + 1), piece)
        }
    }

    /** Vector search over a connector tool's result, with citations naming the connector and tool. */
    suspend fun searchConnector(
        client: EmbeddingClient,
        sourceKey: String,
        citation: String,
        text: String,
        query: String,
    ): RagSearchResult {
        if (query.isBlank()) throw LlmException("Give some words to search for.")
        val all = connectorChunks(citation, text)
        if (all.isEmpty()) throw LlmException("The connector tool returned no text to index for vector search.")
        val truncated = all.size > MAX_CHUNKS
        val chunks = if (truncated) all.take(MAX_CHUNKS) else all
        val signature = signature("mcp", sourceKey, citation, text.length, chunks)
        val kindHint = "Cite the connector and tool from the bracketed source. Call the connector tool directly for full details."
        return search(client, chunks, signature, query, truncated, kindHint)
    }

    /** Keyword search over a connector tool's result, used by Normal text search and Auto fallback. */
    fun searchConnectorText(citation: String, text: String, query: String): String {
        val all = connectorChunks(citation, text)
        if (all.isEmpty()) return "The connector tool returned no text to search."
        val chunks = if (all.size > MAX_CHUNKS) all.take(MAX_CHUNKS) else all
        val terms = query.lowercase(java.util.Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
            .distinct()
        if (terms.isEmpty()) return "Give some words to look for."
        val n = chunks.size
        val lowered = chunks.map { it.text.lowercase(java.util.Locale.ROOT) }
        val df = HashMap<String, Int>()
        for (term in terms) df[term] = lowered.count { it.contains(term) }
        val scored = chunks.indices.map { i ->
            val low = lowered[i]
            var score = 0.0
            for (term in terms) {
                var count = 0
                var at = low.indexOf(term)
                while (at >= 0) {
                    count++
                    at = low.indexOf(term, at + term.length)
                }
                if (count > 0) {
                    val d = df[term] ?: 0
                    val idf = ln(1.0 + (n - d + 0.5) / (d + 0.5))
                    score += idf * (1.0 + ln(count.toDouble()))
                }
            }
            i to score
        }.filter { it.second > 0.0 }.sortedByDescending { it.second }.take(TOP_K)
        if (scored.isEmpty()) {
            return "Nothing in this connector tool result matches those words. " +
                "Try other words or call the connector tool with different arguments."
        }
        val sb = StringBuilder("Best matches (most relevant first):\n")
        for ((i, _) in scored) {
            val chunk = chunks[i]
            val clean = chunk.text.replace(Regex("\\s+"), " ").trim()
            val shown = if (clean.length > 620) clean.take(620).trimEnd() + "\u2026" else clean
            sb.append('[').append(chunk.location).append("] ").append(shown).append('\n')
        }
        sb.append("(Keyword matches from the connector tool result; cite the connector and tool.)")
        return sb.toString()
    }

    private fun signature(kind: String, url: String, title: String, size: Int, chunks: List<RagChunk>): String {
        var textHash = 17
        for (c in chunks) {
            textHash = textHash * 31 + c.location.hashCode()
            textHash = textHash * 31 + c.text.hashCode()
        }
        return kind + "|" + url + "|" + title + "|" + size + "|" + chunks.size + "|" + textHash
    }

    private suspend fun search(
        client: EmbeddingClient,
        chunks: List<RagChunk>,
        signature: String,
        query: String,
        truncated: Boolean,
        kindHint: String,
    ): RagSearchResult {
        var index = synchronized(indexes) { indexes[signature] }
        if (index == null) {
            val embedded = client.embed(chunks.map { it.text })
            index = makeIndex(signature, chunks, embedded.via, embedded.vectors, truncated)
            synchronized(indexes) { indexes[signature] = index }
        }

        var queryResult = client.embed(listOf(query), preferVia = index.via)
        if (queryResult.via != index.via) {
            // The route that built the index is gone or failed. Rebuild with the route that just
            // worked so both the chunks and the question use the same embedding space.
            val rebuilt = client.embed(chunks.map { it.text }, preferVia = queryResult.via)
            index = makeIndex(signature, chunks, rebuilt.via, rebuilt.vectors, truncated)
            synchronized(indexes) { indexes[signature] = index }
            if (queryResult.via != rebuilt.via) {
                queryResult = client.embed(listOf(query), preferVia = rebuilt.via)
            }
            if (queryResult.via != index.via) {
                throw LlmException("The embedding provider changed while searching; try again.")
            }
        }

        val queryVector = normalize(queryResult.vectors.firstOrNull() ?: FloatArray(0))
        if (queryVector.isEmpty()) throw LlmException("The embedding provider returned an empty question vector.")
        if (queryVector.size != index.vectors.firstOrNull()?.size) {
            throw LlmException("The embedding provider returned vectors of different sizes.")
        }

        val ranked = index.chunks.indices.map { i ->
            i to dot(queryVector, index.vectors[i])
        }.sortedByDescending { it.second }.take(TOP_K)

        val sb = StringBuilder()
        sb.append("Vector search RAG results (via ").append(index.via).append(", cosine similarity")
        if (truncated) sb.append(", first ").append(index.chunks.size).append(" chunks")
        sb.append("):\n")
        for ((i, score) in ranked) {
            val chunk = index.chunks[i]
            val clean = chunk.text.replace(Regex("\\s+"), " ").trim()
            val shown = if (clean.length > 720) clean.take(720).trimEnd() + "\u2026" else clean
            sb.append('[').append(chunk.location).append("] score ")
                .append(String.format(java.util.Locale.US, "%.3f", score)).append('\n')
            sb.append(shown).append('\n')
        }
        sb.append("(These are semantic matches, not exact keyword matches. ").append(kindHint).append(')')
        return RagSearchResult(sb.toString(), index.via)
    }

    private fun makeIndex(
        signature: String,
        chunks: List<RagChunk>,
        via: String,
        vectors: List<FloatArray>,
        truncated: Boolean,
    ): Index {
        if (vectors.size != chunks.size) {
            throw LlmException("The embedding provider returned an incomplete index.")
        }
        val normalized = vectors.map { normalize(it) }
        if (normalized.any { it.isEmpty() }) {
            throw LlmException("The embedding provider returned an empty or invalid vector.")
        }
        val dim = normalized.first().size
        if (normalized.any { it.size != dim }) {
            throw LlmException("The embedding provider returned vectors of different sizes.")
        }
        return Index(signature, via, chunks, normalized, truncated)
    }

    private fun normalize(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x.toDouble()
        val norm = sqrt(sum)
        if (norm <= 0.0 || !norm.isFinite()) return FloatArray(0)
        val out = FloatArray(v.size)
        for (i in v.indices) out[i] = (v[i] / norm).toFloat()
        return out
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        if (a.size != b.size || a.isEmpty()) return 0.0
        var sum = 0.0
        for (i in a.indices) sum += a[i].toDouble() * b[i].toDouble()
        return sum
    }
}

/** Splits extracted PDF text into small overlapping pieces so semantic search can find details. */
internal fun splitPdfForRag(text: String, maxChars: Int): List<String> {
    val out = ArrayList<String>()
    if (text.isBlank()) return out
    var start = 0
    while (start < text.length) {
        var end = minOf(text.length, start + maxChars)
        if (end < text.length) {
            val slice = text.substring(start, end)
            val cut = maxOf(
                slice.lastIndexOf('\n'),
                slice.lastIndexOf(". "),
                slice.lastIndexOf("; "),
                slice.lastIndexOf(' '),
            )
            if (cut > slice.length / 2) end = start + cut + 1
        }
        val piece = text.substring(start, end).trim()
        if (piece.isNotEmpty()) out.add(piece)
        if (end >= text.length) break
        start = maxOf(end - RAG_OVERLAP_CHARS, start + 1)
    }
    return out
}

/** The PDF chunk size adapts so a large document still fits the index budget. */
internal fun pdfRagChunkChars(totalChars: Int, maxChunks: Int = 160): Int {
    if (totalChars <= 0) return MIN_PDF_CHUNK
    return ((totalChars + maxChunks - 1) / maxChunks).coerceIn(MIN_PDF_CHUNK, MAX_PDF_CHUNK)
}

private const val MIN_PDF_CHUNK = 800
private const val MAX_PDF_CHUNK = 3200
private const val RAG_OVERLAP_CHARS = 120
