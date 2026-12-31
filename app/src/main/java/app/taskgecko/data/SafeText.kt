package app.taskgecko.data

/**
 * Removes characters that can break Android's text layout or serialization: control characters
 * (except tabs and newlines) and unpaired UTF-16 surrogates. Valid text is returned unchanged.
 */
fun sanitizeDisplayText(raw: String, maxLength: Int = 20_000): String {
    if (raw.isEmpty() || maxLength <= 0) return ""
    val limit = maxLength.coerceAtMost(Int.MAX_VALUE - 1)
    val out = StringBuilder(minOf(raw.length, limit))
    var i = 0
    while (i < raw.length && out.length < limit) {
        val c = raw[i]
        when {
            c == '\n' || c == '\t' -> out.append(c)
            c == '\r' -> out.append('\n')
            c.code < 0x20 || c.code == 0x7F -> Unit
            c.isHighSurrogate() -> {
                if (i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                    if (out.length + 2 > limit) break
                    out.append(c)
                    out.append(raw[i + 1])
                    i++
                }
            }
            c.isLowSurrogate() -> Unit
            else -> out.append(c)
        }
        i++
    }
    return out.toString()
}

/** Clean text fields that are shown in the UI or saved back to disk. */
fun McpServer.sanitized(): McpServer = copy(
    id = sanitizeDisplayText(id, 200),
    name = sanitizeDisplayText(name, 300),
    url = sanitizeDisplayText(url, 4_000),
    headerName = sanitizeDisplayText(headerName, 200),
    headerValue = sanitizeDisplayText(headerValue, 8_000),
    toolPolicies = toolPolicies.entries.take(500).associate {
        sanitizeDisplayText(it.key, 300) to sanitizeDisplayText(it.value, 40)
    },
    extraHeaders = extraHeaders.entries.take(64).associate {
        sanitizeDisplayText(it.key, 200) to sanitizeDisplayText(it.value, 8_000)
    },
    description = sanitizeDisplayText(description, 4_000),
    registryName = sanitizeDisplayText(registryName, 300),
    secretHeaders = secretHeaders.take(64).map { sanitizeDisplayText(it, 200) }.toSet(),
    protocolVersion = sanitizeDisplayText(protocolVersion, 100),
    serverInfo = sanitizeDisplayText(serverInfo, 500),
    lastCheckNote = sanitizeDisplayText(lastCheckNote, 2_000),
)

/** Clean a saved chat before it is loaded into the UI. */
fun Chat.sanitized(): Chat = copy(
    id = sanitizeDisplayText(id, 200),
    title = sanitizeDisplayText(title, 200),
    entries = entries.takeLast(400).map { e ->
        e.copy(
            kind = sanitizeDisplayText(e.kind, 40),
            text = sanitizeDisplayText(e.text, 200_000),
            detail = e.detail?.let { sanitizeDisplayText(it, 50_000) },
            route = e.route?.let { sanitizeDisplayText(it, 300) },
            attempts = e.attempts.take(20).map { sanitizeDisplayText(it, 300) },
        )
    },
    projectId = projectId?.let { sanitizeDisplayText(it, 200) },
)

/** Clean saved AI provider fields before they are shown or sent. */
fun Provider.sanitized(): Provider = copy(
    id = sanitizeDisplayText(id, 200),
    name = sanitizeDisplayText(name, 200),
    baseUrl = sanitizeDisplayText(baseUrl, 2_000),
    apiKey = sanitizeDisplayText(apiKey, 8_000),
    embeddingModel = sanitizeDisplayText(embeddingModel, 300),
)

/** Clean saved model aliases and their fallback routes. */
fun ModelAlias.sanitized(): ModelAlias = copy(
    name = sanitizeDisplayText(name, 200),
    routes = routes.take(40).map {
        it.copy(
            provider = sanitizeDisplayText(it.provider, 200),
            model = sanitizeDisplayText(it.model, 300),
        )
    },
)

/** Clean saved long-term memory facts and project folders. */
fun MemoryItem.sanitized(): MemoryItem = copy(
    id = sanitizeDisplayText(id, 200),
    text = sanitizeDisplayText(text, 2_000),
    sourceChatId = sanitizeDisplayText(sourceChatId, 200),
)

fun ChatProject.sanitized(): ChatProject = copy(
    id = sanitizeDisplayText(id, 200),
    name = sanitizeDisplayText(name, 120),
    instructions = sanitizeDisplayText(instructions, 8_000),
    memory = memory.take(500).map { it.sanitized() },
)

fun MemoryData.sanitized(): MemoryData = copy(
    global = global.take(500).map { it.sanitized() },
    projects = projects.take(100).map { it.sanitized() },
)

fun HistoryEntry.sanitized(): HistoryEntry = copy(
    url = sanitizeDisplayText(url, 4_000),
    title = sanitizeDisplayText(title, 1_000),
)
