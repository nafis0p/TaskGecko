package app.taskgecko.mcp

import app.taskgecko.data.McpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.UUID

/** Shared rules for remote MCP endpoints. */
object McpHttp {
    const val USER_AGENT = "TaskGecko/2.0"

    /** HTTPS everywhere, or HTTP only on the loopback host for a local development server. */
    fun isAllowedUrl(url: String): Boolean {
        val u = url.trim().toHttpUrlOrNull() ?: return false
        if (u.username.isNotEmpty() || u.password.isNotEmpty()) return false
        if (u.scheme == "https") return true
        if (u.scheme != "http") return false
        val host = u.host.lowercase()
        return host == "localhost" || host == "127.0.0.1" || host == "0.0.0.0" ||
            host == "::1" || host == "[::1]" || host == "::" || host == "[::]" || host == "10.0.2.2"
    }

    /**
     * The unspecified address 0.0.0.0 (or ::) means this device when typed directly, but Firefox
     * and some HTTP stacks refuse to connect to it. Map it to 127.0.0.1 / ::1 so local MCP servers
     * behave the same as with an explicit loopback address.
     */
    fun normalizeLocal(url: String): String {
        val trimmed = url.trim()
        val u = trimmed.toHttpUrlOrNull() ?: return trimmed
        if (u.scheme != "http" && u.scheme != "https") return trimmed
        val fixed = when (u.host.lowercase()) {
            "0.0.0.0" -> "127.0.0.1"
            "::", "[::]", "0:0:0:0:0:0:0:0", "[0:0:0:0:0:0:0:0]" -> "::1"
            "::ffff:0.0.0.0", "[::ffff:0.0.0.0]" -> "::1"
            else -> return trimmed
        }
        return u.newBuilder().host(fixed).build().toString()
    }

    fun hostOf(url: String): String = url.trim().toHttpUrlOrNull()?.host ?: url.take(60)
}

/** One credential or URL variable a registry connector asks for. */
data class McpInputField(
    val key: String,
    val label: String,
    val description: String,
    val secret: Boolean,
    val required: Boolean,
    val defaultValue: String = "",
    val inUrl: Boolean = false,
)

data class McpRegistryHeader(
    val name: String,
    val valueTemplate: String,
    val description: String,
    val required: Boolean,
    val secret: Boolean,
    /** Header-scoped variables referenced inside valueTemplate (InputWithVariables). */
    val variables: Map<String, McpRegistryVariable> = emptyMap(),
    /** Static default for a header whose value template is empty. */
    val defaultValue: String = "",
)

data class McpRegistryVariable(
    val name: String,
    val description: String,
    val required: Boolean,
    val secret: Boolean,
    val defaultValue: String,
)

data class McpRegistryRemote(
    val type: String,
    val url: String,
    val headers: List<McpRegistryHeader>,
    val variables: List<McpRegistryVariable>,
)

data class McpRegistryServer(
    val registryName: String,
    val title: String,
    val description: String,
    val version: String,
    val websiteUrl: String,
    val repositoryUrl: String,
    val remotes: List<McpRegistryRemote>,
)

/** The result of turning a registry entry plus the user's answers into a server to add. */
data class RegistryResolution(
    val server: McpServer?,
    val missing: List<McpInputField>,
    val error: String,
)

private val mcpJson = Json { ignoreUnknownKeys = true }
private val PLACEHOLDER = Regex("\\{([^{}]+)\\}")

/** Removes characters that can break Android text layout (control chars, lone surrogates). */
private fun cleanText(raw: String): String = buildString(raw.length) {
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        when {
            c == '\t' || c == '\n' || c == '\r' -> append(c)
            c.code < 0x20 || c.code == 0x7F -> Unit
            c.isHighSurrogate() -> {
                if (i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                    append(c)
                    append(raw[i + 1])
                    i++
                }
            }
            c.isLowSurrogate() -> Unit
            else -> append(c)
        }
        i++
    }
}

private fun JsonObject.str(name: String): String =
    (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.let(::cleanText).orEmpty()

private fun JsonObject.bool(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.booleanOrNull

private fun placeholdersIn(template: String): List<String> =
    PLACEHOLDER.findAll(template).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.distinct().toList()

private fun humanizeKey(raw: String): String {
    val words = raw.trim().replace(Regex("[_.\\-]+"), " ").split(Regex("\\s+")).filter { it.isNotBlank() }
    if (words.isEmpty()) return raw
    return words.joinToString(" ") { word ->
        when (word.lowercase()) {
            "api" -> "API"
            "id" -> "ID"
            "url" -> "URL"
            "uri" -> "URI"
            "pat" -> "PAT"
            "oauth" -> "OAuth"
            "mcp" -> "MCP"
            else -> word.replaceFirstChar { it.titlecase() }
        }
    }
}

private fun labelFor(key: String, headerName: String = ""): String {
    val lower = key.lowercase()
    if (lower == "token" || lower == "api_key" || lower == "apikey" || lower == "key") {
        return if (headerName.equals("Authorization", ignoreCase = true)) "API key / token" else "$headerName value"
    }
    return humanizeKey(key)
}

private val wholeHeaderKeyPrefix = "header:"

private fun wholeHeaderKey(name: String): String = wholeHeaderKeyPrefix + name.trim()

/**
 * Official/popular registry entries that sort far down the registry's alphabetical list (for
 * example io.github.github/... comes after hundreds of io.github.0... names). When the search
 * mentions one of these services we fetch that exact entry and show it first.
 */
private val pinnedServers = linkedMapOf(
    "github" to "io.github.github/github-mcp-server",
    "linear" to "app.linear/linear",
    "notion" to "com.notion/mcp",
    "atlassian" to "com.atlassian/atlassian-mcp-server",
    "figma" to "com.figma.mcp/mcp",
    "stripe" to "com.stripe/mcp",
    "cloudflare" to "com.cloudflare.mcp/mcp",
    "supabase" to "com.supabase/mcp",
)

/** Search the official MCP Registry, keeping only servers with a supported remote transport. */
object McpRegistry {
    suspend fun search(http: OkHttpClient, query: String): List<McpRegistryServer> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.length < 3) throw IOException("Type at least 3 characters to search the MCP Registry.")
        val out = ArrayList<McpRegistryServer>()
        val seen = HashSet<String>()
        val lower = q.lowercase()
        for ((keyword, exactName) in pinnedServers) {
            if (!lower.contains(keyword)) continue
            // A pinned lookup is a bonus: if it fails for any reason, the main search still runs.
            val pinned = runCatching {
                fetch(http, exactName, limit = 10).filter { it.registryName.equals(exactName, ignoreCase = true) }
            }.getOrDefault(emptyList())
            for (item in pinned) if (seen.add(item.registryName)) out.add(item)
        }
        for (item in fetch(http, q, limit = 50)) if (seen.add(item.registryName)) out.add(item)
        // Keep the result list small enough to render comfortably in a scrollable settings card.
        out.take(25)
    }

    /**
     * Imports a server manifest from a URL that is not listed in the registry search, for example a
     * server.json file or a registry API detail URL. Only Streamable HTTP remotes are accepted.
     */
    suspend fun importFromUrl(http: OkHttpClient, rawUrl: String): McpRegistryServer = withContext(Dispatchers.IO) {
        val url = McpHttp.normalizeLocal(rawUrl.trim())
        if (!McpHttp.isAllowedUrl(url)) {
            throw IOException("Enter an HTTPS registry URL (a server.json or registry API URL).")
        }
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", McpHttp.USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = body.trim().take(160)
                throw IOException(
                    "Registry URL replied HTTP ${resp.code}" + if (detail.isNotEmpty()) ": $detail" else ".",
                )
            }
            val root = runCatching { mcpJson.parseToJsonElement(body) }.getOrNull()
                ?: throw IOException("The registry URL did not return JSON.")
            findImportedServer(root)
                ?: throw IOException(
                    "No remote Streamable HTTP connector was found at that URL. " +
                        "Check that it is a server.json or registry entry with a remotes list.",
                )
        }
    }

    private fun findImportedServer(el: JsonElement?): McpRegistryServer? {
        when (el) {
            is JsonObject -> {
                if (el["remotes"] is JsonArray) {
                    parseServer(el)?.let { return it }
                }
                val nested = el["server"] as? JsonObject
                if (nested != null) parseServer(nested)?.let { return it }
                val list = el["servers"] as? JsonArray
                if (list != null) {
                    for (item in list) {
                        val wrapper = item as? JsonObject ?: continue
                        val srv = wrapper["server"] as? JsonObject ?: wrapper
                        parseServer(srv)?.let { return it }
                    }
                }
            }
            is JsonArray -> {
                for (item in el) findImportedServer(item)?.let { return it }
            }
            else -> Unit
        }
        return null
    }

    private fun fetch(http: OkHttpClient, query: String, limit: Int): List<McpRegistryServer> {
        val url = "https://registry.modelcontextprotocol.io/v0/servers".toHttpUrl().newBuilder()
            .addQueryParameter("search", query)
            .addQueryParameter("version", "latest")
            .addQueryParameter("limit", limit.toString())
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", McpHttp.USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = body.trim().take(160)
                throw IOException("MCP Registry replied HTTP ${resp.code}" + if (detail.isNotEmpty()) ": $detail" else ".")
            }
            val root = runCatching { mcpJson.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: throw IOException("The MCP Registry returned an unexpected reply.")
            val list = root["servers"] as? JsonArray ?: JsonArray(emptyList())
            val out = ArrayList<McpRegistryServer>()
            val seen = HashSet<String>()
            for (el in list) {
                val wrapper = el as? JsonObject ?: continue
                val meta = wrapper["_meta"] as? JsonObject
                val official = meta?.get("io.modelcontextprotocol.registry/official") as? JsonObject
                if (official?.bool("isLatest") == false) continue
                val srv = wrapper["server"] as? JsonObject ?: continue
                // One malformed registry entry must never take down the whole search.
                val parsed = runCatching { parseServer(srv) }.getOrNull() ?: continue
                if (seen.add(parsed.registryName)) out.add(parsed)
            }
            return out
        }
    }

    private fun parseServer(srv: JsonObject): McpRegistryServer? {
        val name = srv.str("name")
        if (name.isBlank()) return null
        val remotes = ArrayList<McpRegistryRemote>()
        val seenRemotes = HashSet<String>()
        val rawRemotes = srv["remotes"] as? JsonArray ?: return null
        for (r in rawRemotes) {
            val ro = r as? JsonObject ?: continue
            val type = ro.str("type").lowercase()
            // Only Streamable HTTP is supported; SSE-only and local package entries are skipped.
            if (type != "streamable-http" && type != "streamable_http") continue
            val rawUrl = ro.str("url")
            if (rawUrl.isBlank()) continue
            val key = type + "|" + rawUrl
            if (!seenRemotes.add(key)) continue
            fun parseVariables(obj: JsonObject?): Map<String, McpRegistryVariable> {
                val out = LinkedHashMap<String, McpRegistryVariable>()
                obj?.forEach { (varName, value) ->
                    val vo = value as? JsonObject ?: return@forEach
                    out[varName] = McpRegistryVariable(
                        name = varName,
                        description = vo.str("description"),
                        required = vo.bool("isRequired") ?: false,
                        secret = vo.bool("isSecret") ?: false,
                        defaultValue = vo.str("value").ifBlank { vo.str("default") },
                    )
                }
                return out
            }
            val variables = parseVariables(ro["variables"] as? JsonObject)
            val headers = ArrayList<McpRegistryHeader>()
            (ro["headers"] as? JsonArray)?.forEach { h ->
                val ho = h as? JsonObject ?: return@forEach
                val headerName = ho.str("name")
                if (headerName.isBlank()) return@forEach
                val headerVars = parseVariables(ho["variables"] as? JsonObject)
                val template = ho.str("value")
                var required = ho.bool("isRequired") ?: false
                var secret = ho.bool("isSecret") ?: false
                // Header-level variables can mark the credential as required/secret even when the
                // header itself leaves those flags at their defaults.
                for (key in placeholdersIn(template)) {
                    val v = headerVars[key] ?: continue
                    if (v.required) required = true
                    if (v.secret) secret = true
                }
                headers.add(
                    McpRegistryHeader(
                        name = headerName,
                        valueTemplate = template,
                        description = ho.str("description"),
                        required = required,
                        secret = secret,
                        variables = headerVars,
                        defaultValue = ho.str("default"),
                    ),
                )
            }
            remotes.add(McpRegistryRemote(type, rawUrl, headers, variables.values.toList()))
        }
        if (remotes.isEmpty()) return null
        val repo = srv["repository"] as? JsonObject
        return McpRegistryServer(
            registryName = name,
            title = srv.str("title").ifBlank { name.substringAfterLast('/') },
            description = srv.str("description"),
            version = srv.str("version"),
            websiteUrl = srv.str("websiteUrl"),
            repositoryUrl = repo?.str("url").orEmpty(),
            remotes = remotes,
        )
    }
}

/** The fields the dialog should ask for: URL placeholders and templated headers. */
fun McpRegistryRemote.inputFields(): List<McpInputField> {
    val varByName = variables.associateBy { it.name }
    val out = LinkedHashMap<String, McpInputField>()
    fun add(
        key: String,
        headerName: String,
        headerDescription: String,
        headerSecret: Boolean,
        required: Boolean,
        inUrl: Boolean,
        headerVariables: Map<String, McpRegistryVariable> = emptyMap(),
    ) {
        val existing = out[key]
        val variable = headerVariables[key] ?: varByName[key]
        val secret = headerSecret || variable?.secret == true
        val description = buildList {
            if (headerDescription.isNotBlank()) add(headerDescription)
            if (!variable?.description.isNullOrBlank() && variable.description != headerDescription) add(variable.description)
        }.joinToString(" ")
        if (existing == null) {
            out[key] = McpInputField(
                key = key,
                label = labelFor(key, headerName),
                description = description,
                secret = secret,
                required = required,
                defaultValue = variable?.defaultValue.orEmpty(),
                inUrl = inUrl,
            )
        } else {
            out[key] = existing.copy(
                description = existing.description.ifBlank { description },
                secret = existing.secret || secret,
                required = existing.required || required,
                inUrl = existing.inUrl || inUrl,
            )
        }
    }
    for (key in placeholdersIn(url)) {
        add(key, "", "", false, true, true)
    }
    for (header in headers) {
        val template = header.valueTemplate.trim()
        if (template.isEmpty()) {
            // The registry lists this header with no value template: the user supplies its value.
            val key = wholeHeaderKey(header.name)
            val label = if (header.name.equals("Authorization", ignoreCase = true)) {
                "API key / token"
            } else {
                humanizeKey(header.name)
            }
            out[key] = McpInputField(
                key = key,
                label = label,
                description = header.description,
                secret = header.secret,
                required = header.required,
                defaultValue = header.defaultValue,
            )
            continue
        }
        val keys = placeholdersIn(template)
        for (key in keys) {
            val v = header.variables[key]
            add(
                key = key,
                headerName = header.name,
                headerDescription = header.description,
                headerSecret = header.secret || v?.secret == true,
                required = header.required || v?.required == true,
                inUrl = false,
                headerVariables = header.variables,
            )
        }
    }
    return out.values.toList()
}

/** Builds the McpServer to save from a registry entry and the values typed into the dialog. */
fun buildRegistryServer(
    meta: McpRegistryServer,
    remote: McpRegistryRemote,
    values: Map<String, String>,
    allowMissingRequired: Boolean = false,
): RegistryResolution {
    val fields = remote.inputFields()
    val fieldByKey = fields.associateBy { it.key }
    fun valueOf(key: String): String =
        (values[key] ?: fieldByKey[key]?.defaultValue.orEmpty()).trim()

    val missing = LinkedHashMap<String, McpInputField>()
    val urlVars = placeholdersIn(remote.url)
    for (key in urlVars) {
        if (valueOf(key).isEmpty()) {
            fieldByKey[key]?.let { missing[key] = it }
                ?: missing.putIfAbsent(key, McpInputField(key, humanizeKey(key), "", false, true, inUrl = true))
        }
    }
    if (missing.isNotEmpty()) {
        val names = missing.values.joinToString(", ") { it.label }
        return RegistryResolution(
            server = null,
            missing = missing.values.toList(),
            error = "Fill in: $names",
        )
    }
    var url = remote.url
    for (key in urlVars) url = url.replace("{$key}", valueOf(key))
    url = McpHttp.normalizeLocal(url)
    if (url.contains('{') || url.contains('}')) {
        return RegistryResolution(null, emptyList(), "The connector URL still has an unresolved variable.")
    }
    if (!McpHttp.isAllowedUrl(url)) {
        return RegistryResolution(null, emptyList(), "Use an HTTPS server URL (localhost HTTP is allowed for development).")
    }

    var primaryHeaderName = "Authorization"
    var primaryHeaderValue = ""
    val extraHeaders = LinkedHashMap<String, String>()
    val secretHeaders = LinkedHashSet<String>()

    fun putHeader(name: String, value: String, secret: Boolean = false) {
        val headerName = name.trim()
        if (headerName.isBlank() || value.isBlank()) return
        if (secret) secretHeaders.add(headerName)
        if (headerName.equals("Authorization", ignoreCase = true)) {
            primaryHeaderName = headerName
            primaryHeaderValue = value
        } else {
            extraHeaders[headerName] = value
        }
    }

    for (header in remote.headers) {
        val headerName = header.name.trim()
        if (headerName.isBlank()) continue
        val template = header.valueTemplate.trim()
        if (template.isEmpty()) {
            val key = wholeHeaderKey(headerName)
            val raw = valueOf(key)
            if (raw.isEmpty()) {
                if (header.required && !allowMissingRequired) {
                    fieldByKey[key]?.let { missing[key] = it }
                        ?: missing.putIfAbsent(
                            key,
                            McpInputField(
                                key,
                                if (headerName.equals("Authorization", ignoreCase = true)) "API key / token"
                                else humanizeKey(headerName),
                                header.description,
                                header.secret,
                                true,
                            ),
                        )
                }
                // Optional header (for example Apify's token with OAuth fallback) stays omitted.
                continue
            }
            val resolved = if (headerName.equals("Authorization", ignoreCase = true) &&
                !raw.contains(' ') && !raw.contains('\t')
            ) {
                "Bearer $raw"
            } else {
                raw
            }
            putHeader(headerName, resolved, header.secret)
            continue
        }
        val keys = placeholdersIn(template)
        if (keys.isNotEmpty()) {
            val blankKeys = keys.filter { valueOf(it).isEmpty() }
            if (blankKeys.isNotEmpty()) {
                if (header.required && !allowMissingRequired) {
                    for (key in blankKeys) {
                        fieldByKey[key]?.let { missing[key] = it }
                            ?: missing.putIfAbsent(
                                key,
                                McpInputField(key, labelFor(key, header.name), header.description, header.secret, true),
                            )
                    }
                }
                // An optional header or an incomplete one is simply omitted (important for probe).
                continue
            }
        }
        var resolved = template
        for (key in keys) {
            var raw = valueOf(key)
            if (template.startsWith("Bearer ", ignoreCase = true) && raw.startsWith("Bearer ", ignoreCase = true)) {
                raw = raw.substring(7).trim()
            }
            resolved = resolved.replace("{$key}", raw)
        }
        val headerSecret = header.secret || keys.any { header.variables[it]?.secret == true }
        putHeader(headerName, resolved, headerSecret)
    }

    if (missing.isNotEmpty() && !allowMissingRequired) {
        val names = missing.values.joinToString(", ") { it.label }
        return RegistryResolution(null, missing.values.toList(), "Fill in: $names")
    }

    val server = McpServer(
        id = UUID.randomUUID().toString(),
        name = meta.title.ifBlank { meta.registryName.substringAfterLast('/') },
        url = url,
        headerName = primaryHeaderName,
        headerValue = primaryHeaderValue,
        enabled = true,
        extraHeaders = extraHeaders,
        description = meta.description,
        registryName = meta.registryName,
        secretHeaders = secretHeaders,
    )
    return RegistryResolution(server, missing.values.toList(), "")
}
