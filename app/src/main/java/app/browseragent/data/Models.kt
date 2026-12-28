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
)

/** Headers sent with every request to this MCP server. Empty header values are ignored. */
fun McpServer.effectiveHeaders(): Map<String, String> = buildMap {
    for ((name, value) in extraHeaders) {
        if (name.isNotBlank() && value.isNotBlank()) put(name.trim(), value)
    }
    if (headerName.isNotBlank() && headerValue.isNotBlank()) put(headerName.trim(), headerValue)
}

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

    /** A tool without a choice runs at once if the server marks it read-only, else it asks. */
    fun defaultFor(readOnly: Boolean): String = if (readOnly) ALWAYS else ASK
}

/** The user's choice for this tool, or the default when none was made. */
fun McpServer.policyFor(tool: String, readOnly: Boolean): String =
    toolPolicies[tool]?.takeIf { it == ToolPolicy.ALWAYS || it == ToolPolicy.ASK || it == ToolPolicy.BLOCK }
        ?: ToolPolicy.defaultFor(readOnly)
