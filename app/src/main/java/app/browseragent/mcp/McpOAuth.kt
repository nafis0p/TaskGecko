package app.browseragent.mcp

import app.browseragent.data.McpOAuthTokens
import app.browseragent.data.McpServer
import app.browseragent.data.McpTokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/** A sign-in error that can be shown to the user. */
class McpOAuthException(message: String, val errorCode: String = "") : IOException(message)

/** Everything needed to run an OAuth 2.1 + PKCE sign-in for an MCP server. */
data class McpOAuthDiscovery(
    val resource: String,
    val authorizationServer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String,
    val scopes: List<String>,
    val challengeScope: String,
    val tokenAuthMethods: List<String>,
    val issuer: String,
) {
    fun requestedScope(): String = challengeScope.ifBlank { scopes.joinToString(" ") }
}

private data class WwwAuth(
    val resourceMetadata: String?,
    val scope: String?,
)

private data class OAuthClient(
    val clientId: String,
    val clientSecret: String,
    val tokenAuthMethod: String,
)

private val oauthJson = Json { ignoreUnknownKeys = true }
private val RESOURCE_METADATA_PARAM = Regex(
    """resource_metadata\s*=\s*(?:"([^"]+)"|([^\s,]+))""",
    RegexOption.IGNORE_CASE,
)
private val SCOPE_PARAM = Regex(
    """(?:^|[\s,])scope\s*=\s*(?:"([^"]*)"|([^\s,]+))""",
    RegexOption.IGNORE_CASE,
)

private fun JsonObject.text(name: String): String =
    (this[name] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

private fun JsonObject.stringList(name: String): List<String> =
    (this[name] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
        ?.filter { it.isNotEmpty() } ?: emptyList()

private fun parseWwwAuthenticate(header: String): WwwAuth {
    val rm = RESOURCE_METADATA_PARAM.find(header)
    val explicit = rm?.groupValues?.let { it[1].ifBlank { it[2] } }?.takeIf { it.isNotBlank() }
    val scopeMatch = SCOPE_PARAM.find(header)
    val scope = scopeMatch?.groupValues?.let { it[1].ifBlank { it[2] } }?.takeIf { it.isNotBlank() }
    return WwwAuth(explicit, scope)
}

private fun originOf(url: String): String? {
    val u = url.toHttpUrlOrNull() ?: return null
    val defaultPort = (u.scheme == "https" && u.port == 443) || (u.scheme == "http" && u.port == 80)
    return u.scheme + "://" + u.host + if (defaultPort) "" else ":" + u.port
}

private fun resourceMetadataCandidates(resourceUrl: String, explicit: String?): List<String> {
    val out = LinkedHashSet<String>()
    if (!explicit.isNullOrBlank()) {
        val resolved = resourceUrl.toHttpUrlOrNull()?.resolve(explicit)?.toString() ?: explicit
        out.add(resolved)
    }
    val origin = originOf(resourceUrl) ?: return out.toList()
    val u = resourceUrl.toHttpUrlOrNull() ?: return out.toList()
    val path = u.encodedPath.trimEnd('/')
    out.add("$origin/.well-known/oauth-protected-resource$path")
    out.add("$origin/.well-known/oauth-protected-resource")
    if (path.isNotEmpty()) out.add("$origin$path/.well-known/oauth-protected-resource")
    return out.toList()
}

private fun authorizationServerCandidates(issuer: String): List<String> {
    val origin = originOf(issuer) ?: return emptyList()
    val base = issuer.trimEnd('/')
    val path = issuer.toHttpUrlOrNull()?.encodedPath?.trimEnd('/').orEmpty()
    val out = LinkedHashSet<String>()
    // RFC 8414 path insertion, issuer-relative (used by Atlassian), and OpenID Connect discovery.
    out.add("$origin/.well-known/oauth-authorization-server$path")
    out.add("$base/.well-known/oauth-authorization-server")
    out.add("$origin/.well-known/openid-configuration$path")
    out.add("$base/.well-known/openid-configuration")
    return out.filter { McpHttp.isAllowedUrl(it) }
}

private fun randomUrlSafe(bytes: Int): String {
    val data = ByteArray(bytes)
    SecureRandom().nextBytes(data)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
}

private fun sha256Base64Url(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.US_ASCII))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

private fun respondHtml(out: OutputStream, status: String, ok: Boolean) {
    val title = if (ok) "Signed in" else "Sign-in did not finish"
    val message = if (ok) {
        "You're signed in. You can close this tab and return to Browser Agent."
    } else {
        "Sign-in was not completed. Return to Browser Agent and try again."
    }
    val html = """
        <!doctype html>
        <html lang="en"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>$title</title>
        <style>
        body{font-family:system-ui,sans-serif;margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#101114;color:#f4f4f5}
        main{max-width:420px;padding:28px;border-radius:20px;background:#1b1d22;border:1px solid #30333b;text-align:center}
        h1{font-size:22px;margin:0 0 10px}p{margin:0;color:#c4c7cf;line-height:1.5}
        </style></head><body><main><h1>$title</h1><p>$message</p></main></body></html>
    """.trimIndent()
    val bytes = html.toByteArray(Charsets.UTF_8)
    val head = "HTTP/1.1 $status\r\n" +
        "Content-Type: text/html; charset=utf-8\r\n" +
        "Content-Length: ${bytes.size}\r\n" +
        "Cache-Control: no-store\r\n" +
        "Connection: close\r\n\r\n"
    runCatching {
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }
}

private fun respondNotFound(out: OutputStream) {
    val bytes = "Not found".toByteArray(Charsets.UTF_8)
    val head = "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain; charset=utf-8\r\n" +
        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
    runCatching {
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }
}

/**
 * Discovers OAuth metadata (RFC 9728 protected resource + RFC 8414 authorization server), registers
 * a public PKCE client dynamically, signs in through the browser, and stores refreshable tokens in
 * the encrypted [McpTokenStore]. Tokens are never sent anywhere except their own token endpoint.
 */
class McpOAuthService(http: OkHttpClient, private val tokenStore: McpTokenStore) {
    private val client = http.newBuilder().callTimeout(35, TimeUnit.SECONDS).build()
    private val noRedirect = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private fun getJson(url: String, headers: Map<String, String> = emptyMap()): JsonObject? {
        var current = url.trim()
        var safeHeaders = headers
        repeat(4) {
            if (!McpHttp.isAllowedUrl(current)) return null
            val builder = Request.Builder()
                .url(current)
                .header("Accept", "application/json")
                .header("User-Agent", McpHttp.USER_AGENT)
                .get()
            for ((name, value) in safeHeaders) {
                if (name.isNotBlank() && value.isNotBlank() && !name.equals("Host", true)) builder.header(name, value)
            }
            noRedirect.newCall(builder.build()).execute().use { resp ->
                if (resp.code in 300..399) {
                    val location = resp.header("Location") ?: return null
                    val next = resp.request.url.resolve(location)?.toString() ?: return null
                    if (!McpHttp.isAllowedUrl(next)) return null
                    // Never forward connector headers after a redirect to another origin.
                    if (originOf(next) != originOf(current)) safeHeaders = emptyMap()
                    current = next
                    return@use
                }
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                return runCatching { oauthJson.parseToJsonElement(body).jsonObject }.getOrNull()
            }
        }
        return null
    }

    /**
     * Finds OAuth metadata for a server, using the WWW-Authenticate challenge and well-known URLs.
     * Returns null when the server does not advertise OAuth at all.
     */
    fun discover(resourceUrl: String, wwwAuthHeader: String, extraHeaders: Map<String, String> = emptyMap()): McpOAuthDiscovery? {
        val resource = resourceUrl.trim()
        if (!McpHttp.isAllowedUrl(resource)) return null
        val challenge = parseWwwAuthenticate(wwwAuthHeader)
        var lastNetworkError: IOException? = null
        var prm: JsonObject? = null
        val resourceOrigin = originOf(resource)
        for (candidate in resourceMetadataCandidates(resource, challenge.resourceMetadata)) {
            if (!McpHttp.isAllowedUrl(candidate)) continue
            try {
                val headers = if (originOf(candidate) == resourceOrigin) extraHeaders else emptyMap()
                val obj = getJson(candidate, headers)
                if (obj != null && obj.stringList("authorization_servers").isNotEmpty()) {
                    prm = obj
                    break
                }
            } catch (e: IOException) {
                lastNetworkError = e
            }
        }
        if (prm == null) {
            lastNetworkError?.let { throw McpOAuthException("Couldn't load OAuth sign-in details: " + (it.message ?: "network error")) }
            return null
        }

        val scopes = prm.stringList("scopes_supported")
        val prmResource = prm.text("resource").ifBlank { resource }
        val authServers = prm.stringList("authorization_servers")
        for (authServer in authServers.take(5)) {
            if (!McpHttp.isAllowedUrl(authServer)) continue
            var asMeta: JsonObject? = null
            var asError: IOException? = null
            for (candidate in authorizationServerCandidates(authServer)) {
                try {
                    val obj = getJson(candidate) ?: continue
                    if (obj.text("authorization_endpoint").isNotBlank() && obj.text("token_endpoint").isNotBlank()) {
                        asMeta = obj
                        break
                    }
                } catch (e: IOException) {
                    asError = e
                }
            }
            val meta = asMeta ?: continue
            val authorizationEndpoint = meta.text("authorization_endpoint")
            val tokenEndpoint = meta.text("token_endpoint")
            if (!McpHttp.isAllowedUrl(authorizationEndpoint) || !McpHttp.isAllowedUrl(tokenEndpoint)) continue
            val registrationEndpoint = meta.text("registration_endpoint")
            return McpOAuthDiscovery(
                resource = prmResource,
                authorizationServer = authServer,
                authorizationEndpoint = authorizationEndpoint,
                tokenEndpoint = tokenEndpoint,
                registrationEndpoint = registrationEndpoint.takeIf { McpHttp.isAllowedUrl(it) }.orEmpty(),
                scopes = scopes,
                challengeScope = challenge.scope.orEmpty(),
                tokenAuthMethods = meta.stringList("token_endpoint_auth_methods_supported"),
                issuer = meta.text("issuer").ifBlank { authServer },
            )
        }
        lastNetworkError?.let { throw McpOAuthException("Couldn't load the sign-in provider: " + (it.message ?: "network error")) }
        throw McpOAuthException("The OAuth sign-in provider did not return usable endpoints.")
    }

    private fun registerClient(discovery: McpOAuthDiscovery, redirectUri: String, scope: String): OAuthClient {
        if (discovery.registrationEndpoint.isBlank()) {
            throw McpOAuthException(
                "This server supports OAuth, but its sign-in provider does not let apps register automatically. " +
                    "Add an API key or header instead if the server offers one.",
            )
        }
        val methods = discovery.tokenAuthMethods
        val chosen = when {
            methods.isEmpty() -> "none"
            methods.any { it.equals("none", true) } -> "none"
            methods.any { it.equals("client_secret_post", true) } -> "client_secret_post"
            methods.any { it.equals("client_secret_basic", true) } -> "client_secret_basic"
            else -> "none"
        }
        val body = buildJsonObject {
            put("client_name", "Browser Agent")
            putJsonArray("redirect_uris") { add(redirectUri) }
            putJsonArray("grant_types") {
                add("authorization_code")
                add("refresh_token")
            }
            putJsonArray("response_types") { add("code") }
            put("token_endpoint_auth_method", chosen)
            if (scope.isNotBlank()) put("scope", scope)
        }
        val req = Request.Builder()
            .url(discovery.registrationEndpoint)
            .header("Accept", "application/json")
            .header("User-Agent", McpHttp.USER_AGENT)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        noRedirect.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw oauthErrorFromResponse("register the app", resp.code, text)
            }
            val obj = runCatching { oauthJson.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw McpOAuthException("The sign-in provider returned an unexpected registration reply.")
            val clientId = obj.text("client_id")
            if (clientId.isBlank()) throw McpOAuthException("The sign-in provider did not return a client id.")
            val clientSecret = obj.text("client_secret")
            val authMethod = obj.text("token_endpoint_auth_method").ifBlank {
                if (clientSecret.isNotBlank()) "client_secret_post" else chosen
            }
            return OAuthClient(
                clientId = clientId,
                clientSecret = clientSecret,
                tokenAuthMethod = authMethod,
            )
        }
    }

    private fun oauthErrorFromResponse(action: String, code: Int, body: String): McpOAuthException {
        val obj = runCatching { oauthJson.parseToJsonElement(body).jsonObject }.getOrNull()
        val err = obj?.text("error").orEmpty()
        val desc = obj?.text("error_description").orEmpty()
        val detail = desc.ifBlank { err }.ifBlank { body.trim().take(160) }
        val message = when {
            detail.isNotBlank() -> "Couldn't $action: $detail"
            else -> "Couldn't $action (HTTP $code)."
        }
        return McpOAuthException(message, err)
    }

    private fun buildAuthorizationUrl(
        discovery: McpOAuthDiscovery,
        clientId: String,
        redirectUri: String,
        state: String,
        challenge: String,
        scope: String,
    ): String {
        val base = discovery.authorizationEndpoint.toHttpUrlOrNull()
            ?: throw McpOAuthException("The sign-in page URL is not valid.")
        val builder = base.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
        if (scope.isNotBlank()) builder.addQueryParameter("scope", scope)
        if (discovery.resource.isNotBlank()) builder.addQueryParameter("resource", discovery.resource)
        return builder.build().toString()
    }

    private fun postTokenForm(endpoint: String, form: FormBody, client: OAuthClient): JsonObject {
        if (!McpHttp.isAllowedUrl(endpoint)) throw McpOAuthException("The token endpoint URL is not valid.")
        val builder = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("User-Agent", McpHttp.USER_AGENT)
            .post(form)
        if (client.tokenAuthMethod == "client_secret_basic" && client.clientSecret.isNotBlank()) {
            val basic = Base64.getEncoder().encodeToString(
                (client.clientId + ":" + client.clientSecret).toByteArray(Charsets.UTF_8),
            )
            builder.header("Authorization", "Basic $basic")
        }
        noRedirect.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw oauthErrorFromResponse("finish sign-in", resp.code, text)
            return runCatching { oauthJson.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw McpOAuthException("The sign-in service returned an unexpected token reply.")
        }
    }

    private fun parseTokens(
        obj: JsonObject,
        discovery: McpOAuthDiscovery,
        client: OAuthClient,
        fallbackScope: String,
    ): McpOAuthTokens {
        val access = obj.text("access_token")
        if (access.isBlank()) throw McpOAuthException("The sign-in service did not return an access token.")
        val expiresIn = (obj["expires_in"] as? JsonPrimitive)?.longOrNull ?: 0L
        return McpOAuthTokens(
            accessToken = access,
            tokenType = obj.text("token_type").ifBlank { "Bearer" },
            refreshToken = obj.text("refresh_token"),
            expiresAt = if (expiresIn > 0) System.currentTimeMillis() + expiresIn * 1000L else 0L,
            tokenEndpoint = discovery.tokenEndpoint,
            clientId = client.clientId,
            clientSecret = client.clientSecret,
            tokenAuthMethod = client.tokenAuthMethod,
            resource = discovery.resource,
            scope = obj.text("scope").ifBlank { fallbackScope },
            issuer = discovery.issuer,
        )
    }

    private fun exchangeCode(
        discovery: McpOAuthDiscovery,
        client: OAuthClient,
        code: String,
        verifier: String,
        redirectUri: String,
        scope: String,
    ): McpOAuthTokens {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("client_id", client.clientId)
            .add("code_verifier", verifier)
        if (discovery.resource.isNotBlank()) form.add("resource", discovery.resource)
        if (client.tokenAuthMethod == "client_secret_post" && client.clientSecret.isNotBlank()) {
            form.add("client_secret", client.clientSecret)
        }
        val obj = postTokenForm(discovery.tokenEndpoint, form.build(), client)
        return parseTokens(obj, discovery, client, scope)
    }

    /**
     * Runs the browser sign-in. The loopback listener only accepts connections from this phone,
     * checks the OAuth state, and closes as soon as the callback is handled.
     */
    suspend fun authorize(
        server: McpServer,
        discovery: McpOAuthDiscovery,
        openUrl: suspend (String) -> Unit,
    ): McpOAuthTokens = withContext(Dispatchers.IO) {
        val scope = discovery.requestedScope()
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0))
            val redirectUri = "http://127.0.0.1:${socket.localPort}/callback"
            val client = registerClient(discovery, redirectUri, scope)
            val verifier = randomUrlSafe(64)
            val challenge = sha256Base64Url(verifier)
            val state = randomUrlSafe(24)
            val authUrl = buildAuthorizationUrl(discovery, client.clientId, redirectUri, state, challenge, scope)
            openUrl(authUrl)

            val deadline = System.currentTimeMillis() + 5 * 60 * 1000L
            var code: String? = null
            var callbackError: String? = null
            var callbackErrorDescription: String? = null
            var callbackIssuer: String? = null
            while (code == null && callbackError == null) {
                currentCoroutineContext().ensureActive()
                if (System.currentTimeMillis() > deadline) {
                    throw McpOAuthException("Sign-in timed out. Tap Sign in to try again.")
                }
                val clientSocket = try {
                    socket.soTimeout = 1000
                    socket.accept()
                } catch (e: SocketTimeoutException) {
                    continue
                }
                clientSocket.use { cs ->
                    cs.soTimeout = 4000
                    val reader = cs.getInputStream().bufferedReader(Charsets.UTF_8)
                    val requestLine = runCatching { reader.readLine() }.getOrNull().orEmpty()
                    while (true) {
                        val line = runCatching { reader.readLine() }.getOrNull() ?: break
                        if (line.isEmpty()) break
                    }
                    val target = requestLine.split(" ").getOrNull(1).orEmpty()
                    val url = ("http://127.0.0.1$target").toHttpUrlOrNull()
                    if (url != null && url.encodedPath == "/callback") {
                        val error = url.queryParameter("error")
                        val returnedState = url.queryParameter("state")
                        val returnedCode = url.queryParameter("code")
                        if (error != null) {
                            callbackError = error
                            callbackErrorDescription = url.queryParameter("error_description")
                            respondHtml(cs.getOutputStream(), "400 Bad Request", ok = false)
                        } else if (returnedState != state) {
                            callbackError = "state_mismatch"
                            respondHtml(cs.getOutputStream(), "400 Bad Request", ok = false)
                        } else if (returnedCode.isNullOrBlank()) {
                            callbackError = "missing_code"
                            respondHtml(cs.getOutputStream(), "400 Bad Request", ok = false)
                        } else {
                            code = returnedCode
                            callbackIssuer = url.queryParameter("iss")
                            respondHtml(cs.getOutputStream(), "200 OK", ok = true)
                        }
                    } else {
                        respondNotFound(cs.getOutputStream())
                    }
                }
            }
            if (callbackError != null) {
                val message = when (callbackError) {
                    "access_denied" -> "Sign-in was cancelled or denied."
                    "state_mismatch" -> "Sign-in response did not match this request. Try again."
                    "missing_code" -> "Sign-in did not return a code. Try again."
                    else -> {
                        val detail = callbackErrorDescription.orEmpty().trim().take(200)
                        if (detail.isNotBlank()) "Sign-in failed: $detail" else "Sign-in failed (${callbackError.orEmpty()})."
                    }
                }
                throw McpOAuthException(message, callbackError.orEmpty())
            }
            if (!callbackIssuer.isNullOrBlank() && discovery.issuer.isNotBlank() &&
                callbackIssuer != discovery.issuer
            ) {
                throw McpOAuthException("Sign-in response came from an unexpected provider.")
            }
            val tokens = exchangeCode(discovery, client, code.orEmpty(), verifier, redirectUri, scope)
            tokenStore.saveMcpToken(server.id, tokens)
            tokens
        } finally {
            runCatching { socket.close() }
        }
    }

    fun tokensFor(serverId: String): McpOAuthTokens? = tokenStore.loadMcpToken(serverId)

    /** Exchanges a refresh token for a new access token. Synchronised so one refresh serves all callers. */
    @Synchronized
    fun refreshTokens(serverId: String, failedAccessToken: String? = null): McpOAuthTokens {
        val current = tokenStore.loadMcpToken(serverId)
            ?: throw McpOAuthException("Sign-in required. Tap Sign in to connect.")
        if (failedAccessToken != null && current.accessToken != failedAccessToken) return current
        if (current.refreshToken.isBlank() || current.tokenEndpoint.isBlank()) {
            throw McpOAuthException("Your sign-in expired. Tap Sign in to connect again.")
        }
        val client = OAuthClient(current.clientId, current.clientSecret, current.tokenAuthMethod)
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", current.refreshToken)
            .add("client_id", current.clientId)
        if (current.resource.isNotBlank()) form.add("resource", current.resource)
        if (current.tokenAuthMethod == "client_secret_post" && current.clientSecret.isNotBlank()) {
            form.add("client_secret", current.clientSecret)
        }
        val discovery = McpOAuthDiscovery(
            resource = current.resource,
            authorizationServer = current.issuer,
            authorizationEndpoint = "",
            tokenEndpoint = current.tokenEndpoint,
            registrationEndpoint = "",
            scopes = emptyList(),
            challengeScope = "",
            tokenAuthMethods = emptyList(),
            issuer = current.issuer,
        )
        try {
            val obj = postTokenForm(current.tokenEndpoint, form.build(), client)
            val tokens = parseTokens(obj, discovery, client, current.scope)
            val updated = current.copy(
                accessToken = tokens.accessToken,
                tokenType = tokens.tokenType.ifBlank { current.tokenType },
                refreshToken = tokens.refreshToken.ifBlank { current.refreshToken },
                expiresAt = tokens.expiresAt,
                scope = tokens.scope.ifBlank { current.scope },
            )
            tokenStore.saveMcpToken(serverId, updated)
            return updated
        } catch (e: McpOAuthException) {
            if (e.errorCode == "invalid_grant" || e.errorCode == "invalid_token" || e.errorCode == "unauthorized_client") {
                tokenStore.clearMcpToken(serverId)
                throw McpOAuthException("Your sign-in expired or was revoked. Tap Sign in to connect again.", e.errorCode)
            }
            throw e
        }
    }
}
