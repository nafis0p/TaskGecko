package app.browseragent.data

import kotlinx.serialization.Serializable

/** An OpenAI-compatible API endpoint. */
@Serializable
data class Provider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String = "",
    /** Optional embedding model id used by Vector search RAG (for example text-embedding-3-small). */
    val embeddingModel: String = "",
)

/** One hop in a fallback chain: provider name + that provider's own model id. */
@Serializable
data class Route(val provider: String, val model: String)

/** A client-facing model name with an ordered list of routes to try. */
@Serializable
data class ModelAlias(val name: String, val routes: List<Route>)

/** A remote MCP server (Streamable HTTP). */
@Serializable
data class McpServer(
    val id: String,
    val name: String,
    val url: String,
    val headerName: String = "Authorization",
    val headerValue: String = "",
    val enabled: Boolean = true,
    /** Per-tool permission: tool name -> "always", "ask" or "block". Missing means the default. */
    val toolPolicies: Map<String, String> = emptyMap(),
    /** Extra fixed headers (for example from a registry connector's metadata). */
    val extraHeaders: Map<String, String> = emptyMap(),
    /** Human description from the MCP Registry, when added from discovery. */
    val description: String = "",
    /** Registry server name, for example io.github.owner/server. Empty for custom connectors. */
    val registryName: String = "",
    /** True when a connection check found OAuth sign-in for this server. */
    val oauthAvailable: Boolean = false,
    /** Header names whose values should be masked in the editor. */
    val secretHeaders: Set<String> = emptySet(),
    /** Last health check time in epoch milliseconds; 0 means never checked. */
    val lastCheckedAt: Long = 0L,
    /** Whether the last health check connected successfully. */
    val lastCheckOk: Boolean = false,
    /** Negotiated MCP protocol version from the last successful handshake. */
    val protocolVersion: String = "",
    /** Server name and version reported by MCP initialize, when available. */
    val serverInfo: String = "",
    /** Short summary from the last check (tool count or error message). */
    val lastCheckNote: String = "",
)

/** Headers sent with every request to this MCP server. Empty header values are ignored. */
fun McpServer.effectiveHeaders(): Map<String, String> = buildMap {
    for ((name, value) in extraHeaders) {
        if (name.isNotBlank() && value.isNotBlank()) put(name.trim(), value)
    }
    if (headerName.isNotBlank() && headerValue.isNotBlank()) put(headerName.trim(), headerValue)
}

private val headerVariable = Regex("[$][{]([A-Za-z0-9_]+)}")

private fun headerVariableValue(variables: Map<String, String>, name: String): String? =
    variables[name]?.takeIf { it.isNotEmpty() }
        ?: variables[name.lowercase()]?.takeIf { it.isNotEmpty() }

/** Substitutes ${name} placeholders from the user's personal-data placeholders (stored encrypted). */
fun substituteHeaderVariables(value: String, variables: Map<String, String>): String =
    headerVariable.replace(value) { match ->
        val key = match.groupValues[1]
        val replacement = headerVariableValue(variables, key)
        if (replacement == null) match.value else replacement
    }

/** Header variable names used in value that have no saved placeholder value. */
fun unresolvedHeaderVariables(value: String, variables: Map<String, String>): List<String> =
    headerVariable.findAll(value).map { it.groupValues[1] }
        .filter { headerVariableValue(variables, it) == null }.distinct().toList()

/** Resolves ${name} placeholders and returns the headers to send on the wire. */
fun McpServer.resolvedHeaders(variables: Map<String, String> = emptyMap()): Map<String, String> =
    effectiveHeaders().mapValues { (_, value) -> substituteHeaderVariables(value, variables) }

fun isSensitiveHeaderName(name: String): Boolean {
    val n = name.lowercase()
    return n == "authorization" || n == "cookie" || n == "proxy-authorization" ||
        n.contains("token") || n.contains("api-key") || n.contains("apikey") ||
        n.contains("secret") || n.contains("password") || n.contains("auth") || n.contains("key")
}

/** One editable header row in the connector editor. */
data class McpHeaderEntry(
    val name: String,
    val value: String,
    val secret: Boolean = false,
)

/** Headers of a connector as editable rows, with the primary Authorization header first. */
fun McpServer.headerEntries(): List<McpHeaderEntry> {
    val out = LinkedHashMap<String, McpHeaderEntry>()
    if (headerName.isNotBlank() && headerValue.isNotBlank()) {
        val name = headerName.trim()
        out[name] = McpHeaderEntry(name, headerValue, secretHeaders.contains(name) || isSensitiveHeaderName(name))
    }
    for ((rawName, value) in extraHeaders) {
        val name = rawName.trim()
        if (name.isBlank() || value.isBlank() || out.containsKey(name)) continue
        out[name] = McpHeaderEntry(name, value, secretHeaders.contains(name) || isSensitiveHeaderName(name))
    }
    return out.values.toList()
}

/** Rebuilds a server from editor rows, keeping Authorization in the primary header fields. */
fun McpServer.withHeaderEntries(rows: List<McpHeaderEntry>): McpServer {
    val byName = LinkedHashMap<String, McpHeaderEntry>()
    for (row in rows) {
        val name = row.name.trim()
        val value = row.value.trim()
        if (name.isBlank() || value.isBlank()) continue
        byName[name] = row.copy(name = name, value = value)
    }
    val auth = byName.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }
    val extras = LinkedHashMap<String, String>()
    for ((name, row) in byName) {
        if (name.equals("Authorization", ignoreCase = true)) continue
        extras[name] = row.value
    }
    return copy(
        headerName = auth?.key ?: "Authorization",
        headerValue = auth?.value?.value ?: "",
        extraHeaders = extras,
        secretHeaders = byName.values.filter { it.secret }.map { it.name }.toSet(),
    )
}

/** OAuth token state shown in connector diagnostics. */
data class McpTokenStatus(
    val signedIn: Boolean = false,
    val expiresAt: Long = 0L,
    val canRefresh: Boolean = false,
)

/** OAuth tokens and dynamic-client details for one MCP server (stored encrypted, never in backups). */
@Serializable
data class McpOAuthTokens(
    val accessToken: String = "",
    val tokenType: String = "Bearer",
    val refreshToken: String = "",
    /** Epoch milliseconds; 0 means the server did not say when it expires. */
    val expiresAt: Long = 0L,
    val tokenEndpoint: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    /** none, client_secret_post or client_secret_basic. */
    val tokenAuthMethod: String = "none",
    val resource: String = "",
    val scope: String = "",
    val issuer: String = "",
)

/** Encrypted storage for per-server OAuth tokens. */
interface McpTokenStore {
    fun loadMcpToken(serverId: String): McpOAuthTokens?
    fun saveMcpToken(serverId: String, tokens: McpOAuthTokens)
    fun clearMcpToken(serverId: String)
}

/** The choices for a single MCP tool. */
object ToolPolicy {
    const val ALWAYS = "always"
    const val ASK = "ask"
    const val BLOCK = "block"
    /** Hidden from the AI entirely, unlike Block which keeps it visible but refuses calls. */
    const val DISABLED = "disabled"

    /** A tool without a choice runs at once if the server marks it read-only, else it asks. */
    fun defaultFor(readOnly: Boolean): String = if (readOnly) ALWAYS else ASK
}

/** The user's choice for this tool, or the default when none was made. */
fun McpServer.policyFor(tool: String, readOnly: Boolean): String =
    toolPolicies[tool]?.takeIf {
        it == ToolPolicy.ALWAYS || it == ToolPolicy.ASK || it == ToolPolicy.BLOCK || it == ToolPolicy.DISABLED
    } ?: ToolPolicy.defaultFor(readOnly)
