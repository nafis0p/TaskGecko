package app.taskgecko.mcp

import app.taskgecko.data.DebugLog
import app.taskgecko.data.McpServer
import app.taskgecko.data.friendlyNetworkError
import app.taskgecko.data.resolvedHeaders
import app.taskgecko.data.sanitizeDisplayText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** What a connection check found before adding (or while testing) a connector. */
enum class McpProbeKind {
    /** The connection works with the headers/values provided (or with no credentials at all). */
    READY,
    /** The server advertised OAuth sign-in; adding should start the browser flow. */
    OAUTH,
    /** The server asked for an API key or header that was missing or rejected. */
    CREDENTIALS_REQUIRED,
    /** Network, URL or protocol problem. */
    ERROR,
}

data class McpProbeResult(
    val kind: McpProbeKind,
    val message: String,
    val discovery: McpOAuthDiscovery? = null,
    val httpStatus: Int? = null,
)

/**
 * Tests a connector with one MCP initialize request, without saving anything. The result tells the
 * UI whether it works without an account, needs an API key/header, or should use OAuth sign-in.
 */
object McpProbe {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun probe(
        server: McpServer,
        http: OkHttpClient,
        oauth: McpOAuthService,
        headerVariables: Map<String, String> = emptyMap(),
    ): McpProbeResult = withContext(Dispatchers.IO) {
        val server = server.copy(url = McpHttp.normalizeLocal(server.url))
        if (!McpHttp.isAllowedUrl(server.url)) {
            return@withContext McpProbeResult(
                McpProbeKind.ERROR,
                "Enter an HTTPS server URL (HTTP localhost is allowed for development).",
            )
        }
        val headers = server.resolvedHeaders(headerVariables)
        val hasAuthorization = headers.keys.any { it.equals("Authorization", ignoreCase = true) }
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "initialize")
            putJsonObject("params") {
                put("protocolVersion", "2025-03-26")
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") {
                    put("name", "taskgecko")
                    put("version", "0.1.0")
                }
            }
        }.toString()
        val builder = Request.Builder()
            .url(server.url)
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", "2025-03-26")
            .header("User-Agent", McpHttp.USER_AGENT)
            .post(payload.toRequestBody("application/json".toMediaType()))
        for ((name, value) in headers) {
            if (!name.equals("Host", ignoreCase = true)) builder.header(name, value)
        }
        try {
            http.newCall(builder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    when (val rpc = parseInitializeReply(body, resp.header("Content-Type").orEmpty())) {
                        is InitializeReply.Result -> {
                            val hasCredentialHeader = headers.keys.any { name ->
                                name.equals("Authorization", ignoreCase = true) ||
                                    name.contains("key", ignoreCase = true) ||
                                    name.contains("token", ignoreCase = true) ||
                                    name.contains("auth", ignoreCase = true)
                            }
                            val message = when {
                                hasCredentialHeader ->
                                    "Connected — the connection works with your key or token header."
                                headers.isNotEmpty() ->
                                    "Connected — no sign-up or API key needed (only fixed server headers are sent)."
                                else -> "Connected — no sign-up or key needed."
                            }
                            return@withContext McpProbeResult(McpProbeKind.READY, message, httpStatus = resp.code)
                        }
                        is InitializeReply.RpcError -> {
                            return@withContext McpProbeResult(
                                McpProbeKind.ERROR,
                                "The server rejected the connection: " + rpc.message,
                                httpStatus = resp.code,
                            )
                        }
                        InitializeReply.NotMcp -> {
                            return@withContext McpProbeResult(
                                McpProbeKind.ERROR,
                                "The server replied with a web page instead of an MCP response (HTTP ${resp.code}). " +
                                    "Check that this is the MCP server URL.",
                                httpStatus = resp.code,
                            )
                        }
                    }
                }
                val www = resp.headers("WWW-Authenticate").joinToString(", ")
                val status = resp.code
                if (status == 401 || status == 403) {
                    var discoveryError = ""
                    val discovery = try {
                        oauth.discover(
                            server.url,
                            www,
                            headers.filterKeys { !it.equals("Authorization", ignoreCase = true) },
                        )
                    } catch (e: McpOAuthException) {
                        discoveryError = sanitizeDisplayText(e.message ?: "OAuth metadata request failed", 160)
                        null
                    } catch (e: IOException) {
                        DebugLog.w("McpProbe", "OAuth metadata request failed", e)
                        discoveryError = friendlyNetworkError(e, "OAuth metadata request failed", "the OAuth server")
                        null
                    }
                    if (discovery != null) {
                        if (hasAuthorization) {
                            val oauthHint = if (discovery.registrationEndpoint.isNotBlank()) {
                                "Check the key, or clear it to use OAuth sign-in."
                            } else {
                                "Check the key or token."
                            }
                            return@withContext McpProbeResult(
                                McpProbeKind.CREDENTIALS_REQUIRED,
                                "The server rejected that Authorization header (HTTP $status). $oauthHint",
                                discovery = discovery,
                                httpStatus = status,
                            )
                        }
                        if (discovery.registrationEndpoint.isBlank()) {
                            return@withContext McpProbeResult(
                                McpProbeKind.CREDENTIALS_REQUIRED,
                                "This server uses OAuth, but its provider doesn't allow apps to register for " +
                                    "automatic sign-in. Add an API key or token instead.",
                                discovery = discovery,
                                httpStatus = status,
                            )
                        }
                        return@withContext McpProbeResult(
                            McpProbeKind.OAUTH,
                            "OAuth sign-in is available. You'll approve access in a browser tab.",
                            discovery = discovery,
                            httpStatus = status,
                        )
                    }
                    val oauthNote = if (discoveryError.isNotBlank()) {
                        " OAuth metadata was unavailable (" + discoveryError.take(120) + ")."
                    } else {
                        ""
                    }
                    if (hasAuthorization) {
                        return@withContext McpProbeResult(
                            McpProbeKind.CREDENTIALS_REQUIRED,
                            "The server rejected the Authorization header (HTTP $status). Check the key or header value." +
                                oauthNote,
                            httpStatus = status,
                        )
                    }
                    return@withContext McpProbeResult(
                        McpProbeKind.CREDENTIALS_REQUIRED,
                        "This connector needs an API key or token (HTTP $status)." + oauthNote,
                        httpStatus = status,
                    )
                }
                if (status in 300..399) {
                    return@withContext McpProbeResult(
                        McpProbeKind.ERROR,
                        "The server redirected (HTTP $status). Use the final HTTPS URL of the connector.",
                        httpStatus = status,
                    )
                }
                val detail = snippet(body)
                McpProbeResult(
                    McpProbeKind.ERROR,
                    "Server replied HTTP $status" + if (detail.isNotBlank()) ": $detail" else ".",
                    httpStatus = status,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            DebugLog.w("McpProbe", "Connection check failed", e)
            McpProbeResult(
                McpProbeKind.ERROR,
                friendlyNetworkError(e, "Connection check failed.", "the server"),
            )
        } catch (e: Exception) {
            DebugLog.w("McpProbe", "Connection check failed", e)
            McpProbeResult(
                McpProbeKind.ERROR,
                friendlyNetworkError(e, "Connection check failed.", "the server"),
            )
        }
    }

    private sealed interface InitializeReply {
        data class Result(val result: JsonObject) : InitializeReply
        data class RpcError(val message: String) : InitializeReply
        object NotMcp : InitializeReply
    }

    private fun parseInitializeReply(body: String, contentType: String): InitializeReply {
        val text = body.replace("\r\n", "\n").trim()
        if (text.isEmpty()) return InitializeReply.NotMcp
        val objects = ArrayList<JsonObject>()
        fun collect(el: JsonElement?) {
            when (el) {
                is JsonObject -> objects.add(el)
                is JsonArray -> for (item in el) if (item is JsonObject) objects.add(item)
                else -> Unit
            }
        }
        if (contentType.contains("text/event-stream", ignoreCase = true) || text.startsWith("event:") ||
            text.startsWith("data:")
        ) {
            for (event in text.split("\n\n")) {
                val data = event.lines()
                    .filter { it.startsWith("data:") }
                    .joinToString("\n") { it.removePrefix("data:").trim() }
                if (data.isBlank()) continue
                val el = runCatching { json.parseToJsonElement(data) }.getOrNull() ?: continue
                collect(el)
            }
        } else {
            val el = runCatching { json.parseToJsonElement(text) }.getOrNull()
            collect(el)
        }
        val candidates = objects.filter { it.containsKey("result") || it.containsKey("error") }
        val reply = candidates.firstOrNull { obj ->
            (obj["id"] as? JsonPrimitive)?.longOrNull == 1L
        } ?: candidates.firstOrNull() ?: return InitializeReply.NotMcp
        val error = reply["error"]
        if (error != null) {
            val message = when (error) {
                is JsonObject -> (error["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                is JsonPrimitive -> error.contentOrNull.orEmpty()
                else -> ""
            }
            return InitializeReply.RpcError(message.ifBlank { snippet(error.toString()) })
        }
        val result = reply["result"] as? JsonObject ?: return InitializeReply.NotMcp
        return InitializeReply.Result(result)
    }

    private fun snippet(body: String): String =
        body.replace(Regex("\\s+"), " ").trim().take(140)
}
