package app.taskgecko.mcp

import app.taskgecko.data.McpServer
import app.taskgecko.data.effectiveHeaders
import app.taskgecko.data.resolvedHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

data class McpTool(
    val name: String,
    val description: String,
    val schema: JsonObject,
    val readOnly: Boolean,
)

/** An HTTP failure from an MCP server, with the auth headers needed for OAuth discovery. */
class McpHttpException(
    val status: Int,
    val wwwAuthenticate: String,
    val bodySnippet: String,
    message: String,
) : IOException(message)

/** Minimal MCP client for remote servers over Streamable HTTP (JSON or SSE replies). */
class McpClient(
    private val server: McpServer,
    private val http: OkHttpClient,
    private val oauth: McpOAuthService? = null,
    private val headerVariables: () -> Map<String, String> = { emptyMap() },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val hasManualAuthorization = server.effectiveHeaders().keys.any {
        it.equals("Authorization", ignoreCase = true)
    }
    private var sessionId: String? = null
    private var nextId = 1
    private var negotiatedVersion = "2025-03-26"

    var connected = false
        private set
    var tools: List<McpTool> = emptyList()
        private set

    /** Protocol version negotiated by the MCP initialize handshake. */
    var protocolVersion: String = ""
        private set

    /** Name and version reported by the server in initialize, for diagnostics. */
    var serverName: String = ""
        private set
    var serverVersion: String = ""
        private set

    suspend fun connect(): List<McpTool> = withContext(Dispatchers.IO) {
        sessionId = null
        nextId = 1
        negotiatedVersion = "2025-03-26"
        val init = rpc(
            "initialize",
            buildJsonObject {
                put("protocolVersion", "2025-03-26")
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") {
                    put("name", "taskgecko")
                    put("version", "0.1.0")
                }
            },
        )
        val reported = (init["protocolVersion"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        protocolVersion = reported.ifBlank { "2025-03-26" }
        negotiatedVersion = protocolVersion
        val info = init["serverInfo"] as? JsonObject
        serverName = (info?.get("name") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        serverVersion = (info?.get("version") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "notifications/initialized")
            },
            null,
        )
        val res = rpc("tools/list", buildJsonObject {})
        tools = (res["tools"] as? JsonArray)?.map { parseTool(it.jsonObject) } ?: emptyList()
        connected = true
        tools
    }

    suspend fun callTool(name: String, args: JsonObject): String = withContext(Dispatchers.IO) {
        val res = rpc(
            "tools/call",
            buildJsonObject {
                put("name", name)
                put("arguments", args)
            },
        )
        val text = (res["content"] as? JsonArray)?.joinToString("\n") { c ->
            (c.jsonObject["text"] as? JsonPrimitive)?.contentOrNull ?: c.toString()
        } ?: res.toString()
        if ((res["isError"] as? JsonPrimitive)?.booleanOrNull == true) "ERROR: " + text else text
    }

    private fun parseTool(t: JsonObject): McpTool {
        val readOnly = ((t["annotations"] as? JsonObject)?.get("readOnlyHint") as? JsonPrimitive)
            ?.booleanOrNull == true
        return McpTool(
            name = (t["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            description = (t["description"] as? JsonPrimitive)?.contentOrNull ?: "",
            schema = (t["inputSchema"] as? JsonObject) ?: buildJsonObject { put("type", "object") },
            readOnly = readOnly,
        )
    }

    private fun rpc(method: String, params: JsonObject): JsonObject {
        val id = nextId++
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        val resp = sendWithAuth(req, id) ?: throw IOException("No response from MCP server")
        (resp["error"] as? JsonObject)?.let { throw IOException("MCP error: " + it.toString().take(300)) }
        return (resp["result"] as? JsonObject) ?: buildJsonObject {}
    }

    /** The current OAuth access token, refreshing it first if it is already expired. */
    private fun currentToken(): String? {
        if (hasManualAuthorization) return null
        val oauth = oauth ?: return null
        val current = oauth.tokensFor(server.id) ?: return null
        if (current.expiresAt > 0 && current.expiresAt <= System.currentTimeMillis() && current.refreshToken.isNotBlank()) {
            runCatching { oauth.refreshTokens(server.id, current.accessToken) }
        }
        return oauth.tokensFor(server.id)?.accessToken ?: current.accessToken
    }

    /** Sends a request with OAuth (if any), refreshing once on a 401. */
    private fun sendWithAuth(body: JsonObject, id: Int?): JsonObject? {
        val token = currentToken()
        return try {
            send(body, id, token)
        } catch (e: McpHttpException) {
            if (e.status == 401 && token != null && oauth != null) {
                val fresh = oauth.refreshTokens(server.id, token)
                send(body, id, fresh.accessToken)
            } else {
                throw e
            }
        }
    }

    /** POST one JSON-RPC message. id == null means notification (no reply expected). */
    private fun send(body: JsonObject, id: Int?, oauthToken: String? = null): JsonObject? {
        val b = Request.Builder()
            .url(McpHttp.normalizeLocal(server.url))
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", negotiatedVersion)
            .header("User-Agent", McpHttp.USER_AGENT)
        val headers = server.resolvedHeaders(headerVariables())
        for ((name, value) in headers) {
            if (!name.equals("Host", ignoreCase = true)) b.header(name, value)
        }
        if (oauthToken != null && !hasManualAuthorization) {
            b.header("Authorization", "Bearer " + oauthToken)
        }
        sessionId?.let { b.header("Mcp-Session-Id", it) }
        b.post(body.toString().toRequestBody("application/json".toMediaType()))
        http.newCall(b.build()).execute().use { resp ->
            resp.header("Mcp-Session-Id")?.let { sessionId = it }
            if (!resp.isSuccessful) {
                val text = resp.body?.string().orEmpty().replace(Regex("\\s+"), " ").trim().take(200)
                val www = resp.headers("WWW-Authenticate").joinToString(", ")
                val message = when (resp.code) {
                    401 -> "HTTP 401: sign-in required (OAuth or API key)." + if (text.isNotBlank()) " $text" else ""
                    else -> "HTTP ${resp.code}: " + text.ifBlank { "request failed" }
                }
                throw McpHttpException(resp.code, www, text, message)
            }
            if (id == null) return null
            val text = resp.body?.string().orEmpty()
            return parseBody(text, resp.header("Content-Type").orEmpty(), id)
        }
    }

    private fun parseBody(raw: String, contentType: String, id: Int): JsonObject? {
        val text = raw.replace("\r\n", "\n")
        if (contentType.contains("text/event-stream")) {
            for (event in text.split("\n\n")) {
                val data = event.lines()
                    .filter { it.startsWith("data:") }
                    .joinToString("\n") { it.removePrefix("data:").trim() }
                if (data.isBlank()) continue
                val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                if (matches(obj, id)) return obj
            }
            return null
        }
        val el = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return null
        if (el is JsonArray) {
            return el.firstOrNull { it is JsonObject && matches(it, id) } as? JsonObject
        }
        return (el as? JsonObject)?.takeIf { matches(it, id) }
    }

    private fun matches(obj: JsonObject, id: Int): Boolean =
        (obj["id"] as? JsonPrimitive)?.longOrNull == id.toLong()
}
