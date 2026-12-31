package app.taskgecko.mcp

import app.taskgecko.data.DebugLog
import app.taskgecko.data.McpServer
import app.taskgecko.data.friendlyNetworkError
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

data class McpEntry(
    val exposedName: String,
    val serverId: String,
    val serverName: String,
    val client: McpClient,
    val tool: McpTool,
)

/** Handshake details from a successful MCP connection, for diagnostics. */
data class McpConnectionInfo(
    val protocolVersion: String,
    val serverName: String,
    val serverVersion: String,
    val toolCount: Int,
)

/** Connects to the enabled MCP servers and exposes their tools (cached between runs). */
class McpHub(
    private val http: OkHttpClient,
    private val oauth: McpOAuthService? = null,
    private val headerVariables: () -> Map<String, String> = { emptyMap() },
) {
    private val cache = HashMap<String, McpClient>()

    private fun keyOf(s: McpServer): String {
        val extra = s.extraHeaders.entries
            .sortedBy { it.key }
            .joinToString(";") { it.key + "=" + it.value }
        return listOf(s.id, s.url, s.headerName, s.headerValue, extra).joinToString("|")
    }

    suspend fun load(
        servers: List<McpServer>,
        verbose: Boolean = false,
        errors: MutableMap<String, String>? = null,
        info: MutableMap<String, McpConnectionInfo>? = null,
        log: (String) -> Unit,
    ): List<McpEntry> {
        val out = ArrayList<McpEntry>()
        for (s in servers) {
            val key = keyOf(s)
            try {
                val c = cache.getOrPut(key) { McpClient(s, http, oauth, headerVariables) }
                val fresh = !c.connected
                val tools = if (fresh) c.connect() else c.tools
                if (fresh || verbose) log("MCP " + s.name + ": " + tools.size + " tools")
                info?.put(
                    s.id,
                    McpConnectionInfo(
                        protocolVersion = c.protocolVersion,
                        serverName = c.serverName,
                        serverVersion = c.serverVersion,
                        toolCount = tools.size,
                    ),
                )
                for (t in tools) out.add(McpEntry(exposedName(s.name, t.name), s.id, s.name, c, t))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cache.remove(key)
                DebugLog.w("MCP", "Connection failed for " + s.name, e)
                val message = friendlyNetworkError(e, "Connection failed.", "the server")
                errors?.put(s.id, message)
                log("MCP " + s.name + " failed: " + message)
            }
        }
        return out
    }

    /** Forgets cached connections for one server (after a sign-in, sign-out or edit). */
    fun clear(serverId: String) {
        cache.keys.removeAll { it.startsWith(serverId + "|") }
    }

    fun clearAll() {
        cache.clear()
    }

    private fun exposedName(server: String, tool: String): String =
        ("mcp_" + server + "_" + tool).replace(Regex("[^A-Za-z0-9_-]"), "_").take(64)
}
