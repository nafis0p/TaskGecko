package app.taskgecko.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.taskgecko.agent.AgentViewModel
import app.taskgecko.data.DebugLog
import app.taskgecko.data.McpHeaderEntry
import app.taskgecko.data.McpServer
import app.taskgecko.data.McpTokenStatus
import app.taskgecko.data.ToolPolicy
import app.taskgecko.data.friendlyNetworkError
import app.taskgecko.data.headerEntries
import app.taskgecko.data.sanitizeDisplayText
import app.taskgecko.data.sanitized
import app.taskgecko.data.unresolvedHeaderVariables
import app.taskgecko.data.withHeaderEntries
import app.taskgecko.mcp.McpHttp
import app.taskgecko.mcp.McpInputField
import app.taskgecko.mcp.McpProbeKind
import app.taskgecko.mcp.McpProbeResult
import app.taskgecko.mcp.McpRegistryRemote
import app.taskgecko.mcp.McpRegistryServer
import app.taskgecko.mcp.McpTool
import app.taskgecko.mcp.buildRegistryServer
import app.taskgecko.mcp.inputFields
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.UUID

private sealed interface AddTarget {
    data class Registry(val server: McpRegistryServer) : AddTarget
    object Custom : AddTarget
}

@Composable
private fun McpField(
    label: String,
    value: String,
    secret: Boolean = false,
    multiline: Boolean = false,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = !multiline,
        maxLines = if (multiline) 4 else 1,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    )
}

@Composable
private fun PolicyChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label) })
}

private fun policyLabel(policy: String): String = when (policy) {
    ToolPolicy.ALWAYS -> "Always allow"
    ToolPolicy.BLOCK -> "Blocked"
    ToolPolicy.DISABLED -> "Disabled"
    else -> "Ask"
}

private fun formatCheckTime(ms: Long): String =
    if (ms <= 0L) "" else runCatching {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))
    }.getOrDefault("")

private fun loadMcpServers(vm: AgentViewModel): List<McpServer> =
    try {
        vm.store.mcpServers
    } catch (e: Throwable) {
        DebugLog.e("MCP", "Could not read saved connectors", e)
        emptyList()
    }

private fun loadVault(vm: AgentViewModel): Map<String, String> =
    try {
        vm.store.vault
    } catch (e: Throwable) {
        DebugLog.e("MCP", "Could not read personal data", e)
        emptyMap()
    }

private fun tokenStatusLabel(status: McpTokenStatus?, manualAuth: Boolean): String {
    if (status?.signedIn == true) {
        if (status.expiresAt <= 0L) return "OAuth sign-in saved (expiry not reported)"
        val now = System.currentTimeMillis()
        return when {
            status.expiresAt <= now && status.canRefresh ->
                "OAuth token expired \u2014 will refresh automatically on the next request"
            status.expiresAt <= now -> "OAuth token expired \u2014 reconnect or sign in again"
            else -> "OAuth token valid until " + formatCheckTime(status.expiresAt)
        }
    }
    if (manualAuth) return "Manual header / API key"
    return "No OAuth token saved"
}

private fun recoveryText(
    server: McpServer,
    err: String?,
    signedIn: Boolean,
    manualAuth: Boolean,
    token: McpTokenStatus?,
): String {
    val text = (err ?: server.lastCheckNote).lowercase()
    val authIssue = listOf(
        "401", "403", "oauth", "sign-in", "unauthorized", "revoked", "expired",
        "invalid_grant", "forbidden", "api key", "token",
    ).any { text.contains(it) }
    if (!authIssue) return ""
    return when {
        signedIn -> "Recovery: tap Reconnect to approve access again. If that fails, tap Sign out, then Sign in " +
            "with OAuth and approve the requested scopes. The service may have expired or revoked the old token." +
            if (token?.canRefresh == false) " This token has no refresh token." else ""
        manualAuth -> "Recovery: check that the API key or token is still valid and has the required scopes, update " +
            "the header value above, then run a health check. Clear the Authorization header if the service now " +
            "supports OAuth sign-in."
        server.oauthAvailable || text.contains("oauth") || text.contains("401") ->
            "Recovery: this connector asks for sign-in or a key. Tap Sign in with OAuth if offered, or add an " +
                "API key/token in the headers above, then run a health check."
        else -> "Recovery: check the server URL, whether the service changed its authentication requirements, and " +
            "update your key or reconnect."
    }
}

/** One MCP tool as a compact accordion: tap to see its description and permission choices. */
@Composable
private fun McpToolAccordion(
    name: String,
    description: String,
    readOnly: Boolean,
    policy: String,
    onPolicy: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val disabled = policy == ToolPolicy.DISABLED
    val safeName = sanitizeDisplayText(name, 300)
    val safeDescription = sanitizeDisplayText(description, 4_000)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { open = !open }, modifier = Modifier.weight(1f)) {
                Text(
                    safeName,
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                if (readOnly) "Read-only" else "Write",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                policyLabel(policy),
                style = MaterialTheme.typography.labelSmall,
                color = if (disabled) cs.error else cs.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            AppIcon(
                if (open) "chevron-down" else "chevron-right",
                size = 18.dp,
                tint = cs.onSurfaceVariant,
                fallback = if (open) "\u25be" else "\u25b8",
            )
        }
        if (open) {
            Column(
                Modifier.padding(start = 8.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (safeDescription.isNotBlank()) {
                    Text(safeDescription, style = MaterialTheme.typography.bodySmall)
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PolicyChip("Always allow", policy == ToolPolicy.ALWAYS) { onPolicy(ToolPolicy.ALWAYS) }
                    PolicyChip("Ask", policy == ToolPolicy.ASK) { onPolicy(ToolPolicy.ASK) }
                    PolicyChip("Block", policy == ToolPolicy.BLOCK) { onPolicy(ToolPolicy.BLOCK) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Disable tool (hide it from the AI)",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = disabled,
                        onCheckedChange = { checked ->
                            onPolicy(
                                if (checked) ToolPolicy.DISABLED
                                else if (readOnly) ToolPolicy.ALWAYS else ToolPolicy.ASK,
                            )
                        },
                    )
                }
                if (disabled) {
                    Text(
                        "Disabled tools are not shown to the model and are refused if called.",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ServerToolsSection(
    serverId: String,
    tools: List<McpTool>,
    policies: Map<String, String>,
    onSetPolicy: (String, String) -> Unit,
    onSetPolicies: (Map<String, String>) -> Unit,
) {
    var query by remember(serverId) { mutableStateOf("") }
    val q = query.trim().lowercase()
    val shown = if (q.isEmpty()) tools else tools.filter {
        it.name.lowercase().contains(q) || it.description.lowercase().contains(q)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        HorizontalDivider()
        Text("Tools (" + tools.size + ")", style = MaterialTheme.typography.titleSmall)
        if (tools.isNotEmpty()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search tools") },
                singleLine = true,
                leadingIcon = { AppIcon("search", size = 18.dp, fallback = "\uD83D\uDD0D") },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val updates = tools.filter { it.readOnly }.associate { it.name to ToolPolicy.ALWAYS }
                        if (updates.isNotEmpty()) onSetPolicies(updates)
                    },
                ) { Text("Allow all read-only tools") }
                OutlinedButton(
                    onClick = {
                        val updates = tools.filter { !it.readOnly }.associate { it.name to ToolPolicy.ASK }
                        if (updates.isNotEmpty()) onSetPolicies(updates)
                    },
                ) { Text("Ask for write tools") }
                OutlinedButton(
                    onClick = {
                        if (tools.isNotEmpty()) onSetPolicies(tools.associate { it.name to ToolPolicy.BLOCK })
                    },
                ) { Text("Block all") }
            }
            if (q.isNotEmpty()) {
                Text(
                    "Showing " + shown.size + " of " + tools.size + " tools",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (tools.isEmpty()) {
            Text("No tools were found.", style = MaterialTheme.typography.bodySmall)
        } else if (shown.isEmpty()) {
            Text(
                "No tools match \"" + sanitizeDisplayText(query.trim(), 200) + "\".",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for ((index, t) in shown.withIndex()) {
            key(index.toString() + ":" + t.name) {
                McpToolAccordion(
                    name = t.name,
                    description = t.description,
                    readOnly = t.readOnly,
                    policy = policies[t.name] ?: ToolPolicy.defaultFor(t.readOnly),
                ) { value -> onSetPolicy(t.name, value) }
            }
        }
    }
}

@Composable
private fun HeaderRowsEditor(
    rows: List<McpHeaderEntry>,
    onChange: (List<McpHeaderEntry>) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Headers", style = MaterialTheme.typography.titleSmall)
        if (rows.isEmpty()) {
            Text(
                "No headers set. Add one for an API key or token.",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
        for ((index, row) in rows.withIndex()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = cs.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        McpField(
                            label = "Header name",
                            value = row.name,
                            modifier = Modifier.weight(1f),
                        ) { v ->
                            onChange(rows.toMutableList().also { it[index] = row.copy(name = v) })
                        }
                        Spacer(Modifier.width(6.dp))
                        TextButton(
                            onClick = { onChange(rows.filterIndexed { i, _ -> i != index }) },
                        ) {
                            AppIcon("delete_bin", size = 16.dp, fallback = "\uD83D\uDDD1")
                            Spacer(Modifier.width(4.dp))
                            Text("Remove")
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        McpField(
                            label = "Header value (supports \${name} placeholder)",
                            value = row.value,
                            secret = row.secret,
                            modifier = Modifier.weight(1f),
                        ) { v ->
                            onChange(rows.toMutableList().also { it[index] = row.copy(value = v) })
                        }
                        Spacer(Modifier.width(6.dp))
                        FilterChip(
                            selected = row.secret,
                            onClick = {
                                onChange(rows.toMutableList().also { it[index] = row.copy(secret = !row.secret) })
                            },
                            label = { Text(if (row.secret) "Secret" else "Shown") },
                        )
                    }
                }
            }
        }
        OutlinedButton(onClick = { onChange(rows + McpHeaderEntry("", "", false)) }) {
            Text("Add header")
        }
        Text(
            "Header values can use \${name} placeholders saved under Settings > AI settings > Personal data. " +
                "Secret values are masked here and stored encrypted with the connector.",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
    }
}

@Composable
internal fun McpScreen(vm: AgentViewModel, onOpenUrl: (String) -> Unit) {
    var servers by remember { mutableStateOf(loadMcpServers(vm)) }
    val vault = remember { loadVault(vm) }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<McpRegistryServer>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf("") }
    var addTarget by remember { mutableStateOf<AddTarget?>(null) }
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme

    LaunchedEffect(Unit) {
        DebugLog.i("MCP", "Screen opened (servers=" + servers.size + ")")
    }

    LaunchedEffect(vm.mcpRevision) {
        servers = loadMcpServers(vm)
    }

    fun persist() {
        val clean = servers
            .filter { it.name.isNotBlank() && it.url.isNotBlank() }
            .map { it.sanitized() }
        servers = clean
        vm.setMcpServers(clean)
    }

    fun setPolicy(serverId: String, tool: String, policy: String) {
        servers = servers.map {
            if (it.id == serverId) it.copy(toolPolicies = it.toolPolicies + (tool to policy)) else it
        }
        persist()
    }

    fun setPolicies(serverId: String, updates: Map<String, String>) {
        if (updates.isEmpty()) return
        servers = servers.map {
            if (it.id == serverId) it.copy(toolPolicies = it.toolPolicies + updates) else it
        }
        persist()
    }

    fun runSearch(raw: String) {
        val clean = raw.trim()
        query = raw
        searchError = ""
        if (clean.length < 3) {
            searchError = "Type at least 3 characters to search the MCP Registry."
            return
        }
        scope.launch {
            searching = true
            DebugLog.i("MCP", "Registry search started (query length=" + clean.length + ")")
            try {
                val found = vm.searchMcpConnectors(clean)
                results = found
                searched = true
                DebugLog.i("MCP", "Registry search returned " + found.size + " result(s)")
                if (found.isEmpty()) {
                    searchError = "No remote connectors found for \"" +
                        sanitizeDisplayText(clean, 80) + "\". Try another name, or add a custom connector."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A linkage or engine error while searching should show a friendly message, not close the app.
                DebugLog.e("MCP", "Registry search failed", e)
                results = emptyList()
                searched = true
                searchError = friendlyNetworkError(
                    e,
                    "Search failed. Check your connection and try again.",
                    "the MCP Registry",
                )
            } finally {
                searching = false
            }
        }
    }

    SettingsPage {
        SettingsSection(
            "Find a connector",
            "Search the official MCP Registry for remote servers that work over HTTPS without installing anything.",
            "search",
            "\uD83D\uDD0D",
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsHint(
                    "Remote connectors only: TaskGecko checks the connection before adding. " +
                        "Some work with no sign-up or key, some need an API key, and some use OAuth sign-in in a browser tab.",
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = {
                        query = it
                        searchError = ""
                    },
                    label = { Text("Search connectors") },
                    placeholder = { Text("GitHub, Linear, Notion, Sentry...") },
                    singleLine = true,
                    leadingIcon = { AppIcon("search", size = 20.dp, fallback = "\uD83D\uDD0D") },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { runSearch(query) }),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { runSearch(query) },
                        enabled = !searching && query.trim().length >= 3,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (searching) "Searching..." else "Search registry")
                    }
                    OutlinedButton(
                        onClick = { addTarget = AddTarget.Custom },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Custom connector")
                    }
                }
                Text("Popular searches", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (name in listOf("GitHub", "Linear", "Notion", "Sentry", "Slack", "Atlassian")) {
                        FilterChip(
                            selected = query.equals(name, ignoreCase = true),
                            onClick = { runSearch(name) },
                            label = { Text(name) },
                        )
                    }
                }
                if (searchError.isNotBlank()) {
                    SettingsNote(sanitizeDisplayText(searchError, 500), isError = true)
                }
                if (results.isNotEmpty()) {
                    HorizontalDivider()
                    Text(
                        "Remote results (" + results.size + ")",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    for ((resultIndex, server) in results.withIndex()) {
                        val remote = server.remotes.firstOrNull()
                        val resultTitle = sanitizeDisplayText(
                            server.title.ifBlank { server.registryName.substringAfterLast('/') },
                            300,
                        )
                        val resultRegistry = sanitizeDisplayText(server.registryName, 300)
                        val resultVersion = sanitizeDisplayText(server.version, 80)
                        val resultDescription = sanitizeDisplayText(server.description, 2_000)
                        key("result-" + resultIndex) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = cs.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(verticalAlignment = Alignment.Top) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                resultTitle,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                resultRegistry + if (resultVersion.isNotBlank()) " \u00b7 v" + resultVersion else "",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Spacer(Modifier.width(6.dp))
                                        TextButton(onClick = { addTarget = AddTarget.Registry(server) }) {
                                            AppIcon("new_tab", size = 16.dp, fallback = "+")
                                            Spacer(Modifier.width(4.dp))
                                            Text("Add")
                                        }
                                    }
                                    if (resultDescription.isNotBlank()) {
                                        Text(
                                            resultDescription,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (remote != null) {
                                        Text(
                                            "Remote \u00b7 " + sanitizeDisplayText(McpHttp.hostOf(remote.url), 200) +
                                                if (server.remotes.size > 1) " \u00b7 " + server.remotes.size + " endpoints" else "",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = cs.primary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (searched && !searching && searchError.isBlank()) {
                    Text("No remote connectors found.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        SettingsSection(
            "Your connectors",
            "Search and filter tools, set bulk policies, disable individual tools, and run health checks.",
            "open_in_app",
            "\u2197",
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsHint(
                    "Local stdio servers cannot run on a phone. Connectors are third-party services: the AI only sends them " +
                        "the arguments of tools you allow. OAuth tokens are stored encrypted on this device and are not put in " +
                        "backups. When Ask AI RAG is active, the AI can use mcp_rag_search to retrieve cited passages from " +
                        "allowed connector tools after asking your permission.",
                )
                if (vm.mcpOauthBusy != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = cs.primaryContainer.copy(alpha = 0.6f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                sanitizeDisplayText(
                                    vm.mcpOauthMessage.ifBlank { "Waiting for sign-in in the browser tab..." },
                                    500,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            TextButton(onClick = { vm.cancelMcpOAuth() }) { Text("Cancel sign-in") }
                        }
                    }
                } else if (vm.mcpOauthMessage.isNotBlank()) {
                    SettingsNote(sanitizeDisplayText(vm.mcpOauthMessage, 500))
                }
                if (servers.isEmpty()) {
                    Text(
                        "No connectors yet. Search above or add a custom connector.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                for ((serverIndex, s) in servers.withIndex()) {
                    key(serverIndex.toString() + ":" + s.id) {
                        var headerRows by remember(s.id, serverIndex) { mutableStateOf(s.headerEntries()) }
                        val safeName = sanitizeDisplayText(s.name, 300)
                        val safeRegistryName = sanitizeDisplayText(s.registryName, 300)
                        val safeDescription = sanitizeDisplayText(s.description, 2_000)
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            safeName.ifBlank { "New connector" },
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (safeRegistryName.isNotBlank()) {
                                            Text(
                                                safeRegistryName,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (s.id in vm.mcpSignedInIds) {
                                        Surface(
                                            shape = RoundedCornerShape(50),
                                            color = cs.primary.copy(alpha = 0.14f),
                                            contentColor = cs.primary,
                                        ) {
                                            Text(
                                                "Sign-in saved",
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                            )
                                        }
                                    }
                                }
                                if (safeDescription.isNotBlank()) {
                                    Text(
                                        safeDescription,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                McpField("Name", s.name) { v ->
                                    servers = servers.map { if (it.id == s.id) it.copy(name = v) else it }
                                }
                                McpField("Server URL", s.url) { v ->
                                    servers = servers.map { if (it.id == s.id) it.copy(url = v) else it }
                                }
                                HeaderRowsEditor(rows = headerRows) { newRows ->
                                    headerRows = newRows
                                    val updated = s.withHeaderEntries(newRows)
                                    servers = servers.map { if (it.id == s.id) updated else it }
                                }
                                val missingHeaderVars = headerRows
                                    .flatMap { unresolvedHeaderVariables(it.value, vault) }
                                    .distinct()
                                if (missingHeaderVars.isNotEmpty()) {
                                    Text(
                                        "Missing personal-data placeholder value(s): " +
                                            missingHeaderVars.take(10).joinToString(", ") {
                                                "\${" + sanitizeDisplayText(it, 80) + "}"
                                            } +
                                            ". Add them under Settings > AI settings > Personal data, or the header " +
                                            "will be sent with the placeholder text unchanged.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.error,
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(
                                        checked = s.enabled,
                                        onCheckedChange = { c ->
                                            servers = servers.map { if (it.id == s.id) it.copy(enabled = c) else it }
                                        },
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("Enabled")
                                    Spacer(Modifier.weight(1f))
                                    TextButton(
                                        onClick = {
                                            servers = servers.filter { it.id != s.id }
                                            persist()
                                        },
                                    ) {
                                        AppIcon("delete_bin", size = 16.dp, fallback = "\uD83D\uDDD1")
                                        Spacer(Modifier.width(4.dp))
                                        Text("Delete")
                                    }
                                }
                                val signedIn = s.id in vm.mcpSignedInIds
                                val busy = vm.mcpOauthBusy == s.id
                                val err = vm.mcpErrors[s.id]
                                val rawErr = err ?: if (s.lastCheckedAt > 0L && !s.lastCheckOk) {
                                    s.lastCheckNote.ifBlank { "Last health check failed." }
                                } else {
                                    null
                                }
                                val effectiveErr = rawErr?.let { sanitizeDisplayText(it, 600) }
                                val manualAuth = s.headerEntries().any {
                                    it.name.equals("Authorization", ignoreCase = true) && it.value.isNotBlank()
                                }
                                val token = vm.mcpTokenStatus[s.id]
                                val healthBusy = s.id in vm.mcpHealthChecking
                                val tokenExpired = token?.signedIn == true && token.expiresAt > 0L &&
                                    token.expiresAt <= System.currentTimeMillis()
                                if (effectiveErr != null) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = cs.error.copy(alpha = 0.10f),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(
                                            Modifier.padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Text(
                                                effectiveErr,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.error,
                                            )
                                            val recovery = recoveryText(s, effectiveErr, signedIn, manualAuth, token)
                                            if (recovery.isNotBlank()) {
                                                Text(
                                                    recovery,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = cs.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "Last check: " + if (s.lastCheckedAt > 0L) {
                                            formatCheckTime(s.lastCheckedAt) + " \u00b7 " +
                                                (if (s.lastCheckOk) "OK" else "Failed") +
                                                (if (s.lastCheckNote.isNotBlank()) {
                                                    " \u00b7 " + sanitizeDisplayText(s.lastCheckNote, 100)
                                                } else "")
                                        } else {
                                            "not checked yet"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant,
                                    )
                                    val protocolText = listOf(
                                        sanitizeDisplayText(s.serverInfo, 200).takeIf { it.isNotBlank() },
                                        if (s.protocolVersion.isNotBlank()) {
                                            "MCP protocol " + sanitizeDisplayText(s.protocolVersion, 80)
                                        } else {
                                            null
                                        },
                                    ).filterNotNull().joinToString(" \u00b7 ")
                                    Text(
                                        "Server: " + protocolText.ifBlank { "not reported yet" },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant,
                                    )
                                    Text(
                                        "Auth: " + tokenStatusLabel(token, manualAuth),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (tokenExpired) cs.error else cs.onSurfaceVariant,
                                    )
                                }
                                OutlinedButton(
                                    enabled = !healthBusy,
                                    onClick = {
                                        persist()
                                        vm.checkMcpServer(s.id)
                                    },
                                ) {
                                    AppIcon("refresh", size = 16.dp, fallback = "\u21bb")
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (healthBusy) "Checking..." else "Run health check")
                                }
                                if (signedIn) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            "Signed in with OAuth",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = cs.primary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            enabled = !busy && vm.mcpOauthBusy == null,
                                            onClick = {
                                                servers = servers.map {
                                                    if (it.id == s.id) it.copy(enabled = true) else it
                                                }
                                                persist()
                                                vm.signInMcp(s.id, onOpenUrl)
                                            },
                                        ) { Text("Reconnect") }
                                        TextButton(enabled = !busy, onClick = { vm.signOutMcp(s.id) }) {
                                            Text("Sign out")
                                        }
                                    }
                                } else if (!busy && !manualAuth && shouldOfferOAuth(s, effectiveErr)) {
                                    OutlinedButton(
                                        enabled = vm.mcpOauthBusy == null,
                                        onClick = {
                                            servers = servers.map {
                                                if (it.id == s.id) it.copy(enabled = true) else it
                                            }
                                            persist()
                                            vm.signInMcp(s.id, onOpenUrl)
                                        },
                                    ) {
                                        AppIcon("key", size = 16.dp, fallback = "\uD83D\uDD11")
                                        Spacer(Modifier.width(6.dp))
                                        Text("Sign in with OAuth")
                                    }
                                } else if (busy) {
                                    Text(
                                        "Waiting for sign-in in the browser tab...",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.primary,
                                    )
                                }
                                val tools = vm.mcpTools[s.id]
                                if (tools != null) {
                                    ServerToolsSection(
                                        serverId = s.id,
                                        tools = tools,
                                        policies = s.toolPolicies,
                                        onSetPolicy = { tool, policy -> setPolicy(s.id, tool, policy) },
                                        onSetPolicies = { updates -> setPolicies(s.id, updates) },
                                    )
                                }
                            }
                        }
                    }
                }
                Button(
                    onClick = {
                        persist()
                        vm.testMcp()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    AppIcon("save", size = 18.dp, fallback = "\uD83D\uDCBE")
                    Spacer(Modifier.width(6.dp))
                    Text("Save and test connection")
                }
                if (vm.mcpStatus.isNotBlank()) {
                    Text(
                        sanitizeDisplayText(vm.mcpStatus, 2_000),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }

    val target = addTarget
    if (target != null) {
        when (target) {
            is AddTarget.Registry -> RegistryAddDialog(
                vm = vm,
                meta = target.server,
                onOpenUrl = onOpenUrl,
                onDismiss = { addTarget = null },
                onAdded = {
                    addTarget = null
                    servers = loadMcpServers(vm)
                },
            )
            AddTarget.Custom -> CustomAddDialog(
                vm = vm,
                onOpenUrl = onOpenUrl,
                onDismiss = { addTarget = null },
                onImported = { meta -> addTarget = AddTarget.Registry(meta) },
                onAdded = {
                    addTarget = null
                    servers = loadMcpServers(vm)
                },
            )
        }
    }
}

private fun looksLikeAuthIssue(err: String?): Boolean {
    val text = err?.lowercase() ?: return false
    return text.contains("401") || text.contains("403") || text.contains("oauth") ||
        text.contains("sign-in") || text.contains("unauthorized") || text.contains("key")
}

private fun shouldOfferOAuth(server: McpServer, err: String?): Boolean =
    server.oauthAvailable || looksLikeAuthIssue(err)

@Composable
private fun ProbeStatus(result: McpProbeResult) {
    val cs = MaterialTheme.colorScheme
    val (tint, icon, fallback) = when (result.kind) {
        McpProbeKind.READY -> Triple(cs.primary, "check", "\u2713")
        McpProbeKind.OAUTH -> Triple(cs.tertiary, "key", "\uD83D\uDD11")
        McpProbeKind.CREDENTIALS_REQUIRED -> Triple(cs.error, "warning", "!")
        McpProbeKind.ERROR -> Triple(cs.error, "warning", "!")
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = tint.copy(alpha = 0.12f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            AppIcon(icon, size = 16.dp, tint = tint, fallback = fallback)
            Spacer(Modifier.width(8.dp))
            Text(
                sanitizeDisplayText(result.message, 600),
                style = MaterialTheme.typography.bodySmall,
                color = tint,
            )
        }
    }
}

@Composable
private fun RegistryInputField(field: McpInputField, value: String, onChange: (String) -> Unit) {
    val label = sanitizeDisplayText(
        field.label + if (!field.required && !field.secret) " (optional)" else "",
        200,
    )
    McpField(label, value, secret = field.secret, onChange = onChange)
    if (field.description.isNotBlank()) {
        Text(
            sanitizeDisplayText(field.description, 600),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun RegistryAddDialog(
    vm: AgentViewModel,
    meta: McpRegistryServer,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
    onAdded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var remoteIndex by remember(meta.registryName) { mutableIntStateOf(0) }
    val remote = meta.remotes.getOrElse(remoteIndex) { meta.remotes.first() }
    val fields = remember(remote) {
        try {
            remote.inputFields()
        } catch (e: Throwable) {
            DebugLog.e("MCP", "Could not read connector fields", e)
            emptyList()
        }
    }
    var values by remember(remote) {
        mutableStateOf(fields.filter { it.defaultValue.isNotBlank() }.associate { it.key to it.defaultValue })
    }
    var extraHeaderName by remember(remote) { mutableStateOf("") }
    var extraHeaderValue by remember(remote) { mutableStateOf("") }
    var showHeaderFallback by remember(remote) { mutableStateOf(false) }
    var probe by remember(remote) { mutableStateOf<McpProbeResult?>(null) }
    var checking by remember(remote) { mutableStateOf(false) }
    var error by remember(remote) { mutableStateOf("") }

    fun build(allowMissing: Boolean): Pair<McpServer?, String> {
        val res = buildRegistryServer(meta, remote, values, allowMissingRequired = allowMissing)
        var server = res.server
        if (server != null && extraHeaderValue.isNotBlank()) {
            val name = extraHeaderName.trim().ifBlank { "Authorization" }
            val value = extraHeaderValue.trim()
            server = if (name.equals("Authorization", ignoreCase = true)) {
                server.copy(headerName = name, headerValue = value)
            } else {
                server.copy(extraHeaders = server.extraHeaders + (name to value))
            }
        }
        return Pair(server, res.error)
    }

    fun runProbe(candidate: McpServer) {
        checking = true
        error = ""
        scope.launch {
            val result = try {
                vm.probeMcpCandidate(candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.e("MCP", "Connection check failed", e)
                McpProbeResult(
                    McpProbeKind.ERROR,
                    friendlyNetworkError(e, "Connection check failed.", "the server"),
                )
            }
            probe = result
            if (result.kind == McpProbeKind.CREDENTIALS_REQUIRED && fields.isEmpty() &&
                extraHeaderValue.isBlank()
            ) {
                showHeaderFallback = true
            }
            checking = false
        }
    }

    LaunchedEffect(remote) {
        val candidate = try {
            build(allowMissing = true).first
        } catch (e: Throwable) {
            DebugLog.e("MCP", "Could not build connector for check", e)
            error = friendlyNetworkError(e, "Could not prepare the connection check.", "the connector")
            null
        }
        if (candidate != null) runProbe(candidate)
    }

    fun add() {
        if (checking) return
        val (candidate, err) = build(allowMissing = false)
        if (candidate == null) {
            error = err.ifBlank { "Fill in the required fields." }
            return
        }
        error = ""
        checking = true
        scope.launch {
            val result = try {
                vm.probeMcpCandidate(candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.e("MCP", "Connection check before adding failed", e)
                McpProbeResult(
                    McpProbeKind.ERROR,
                    friendlyNetworkError(e, "Connection check failed.", "the server"),
                )
            }
            probe = result
            checking = false
            when (result.kind) {
                McpProbeKind.READY -> {
                    vm.addMcpServer(candidate, startSignIn = false, onOpenUrl = onOpenUrl)
                    onAdded()
                }
                McpProbeKind.OAUTH -> {
                    vm.addMcpServer(
                        candidate.copy(oauthAvailable = true),
                        startSignIn = true,
                        onOpenUrl = onOpenUrl,
                    )
                    onAdded()
                }
                McpProbeKind.CREDENTIALS_REQUIRED -> {
                    if (fields.isEmpty() && extraHeaderValue.isBlank()) showHeaderFallback = true
                }
                McpProbeKind.ERROR -> Unit
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!checking) onDismiss() },
        title = {
            Text(
                sanitizeDisplayText(
                    meta.title.ifBlank { meta.registryName.substringAfterLast('/') },
                    300,
                ),
            )
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    sanitizeDisplayText(meta.registryName, 300) +
                        if (meta.version.isNotBlank()) " \u00b7 v" + sanitizeDisplayText(meta.version, 80) else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                if (meta.description.isNotBlank()) {
                    Text(
                        sanitizeDisplayText(meta.description, 2_000),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (meta.remotes.size > 1) {
                    Text("Endpoint", style = MaterialTheme.typography.titleSmall)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (i in meta.remotes.indices) {
                            FilterChip(
                                selected = i == remoteIndex,
                                onClick = { remoteIndex = i },
                                label = {
                                    Text(
                                        (i + 1).toString() + ". " +
                                            sanitizeDisplayText(McpHttp.hostOf(meta.remotes[i].url), 200),
                                    )
                                },
                            )
                        }
                    }
                }
                Text(
                    "Remote Streamable HTTP \u00b7 " +
                        sanitizeDisplayText(McpHttp.hostOf(remote.url), 200),
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.primary,
                )
                for (field in fields) {
                    RegistryInputField(
                        field = field,
                        value = values[field.key].orEmpty(),
                        onChange = { v ->
                            values = values + (field.key to v)
                            probe = null
                            error = ""
                        },
                    )
                }
                if (showHeaderFallback) {
                    Text("API key or header", style = MaterialTheme.typography.titleSmall)
                    McpField("Header name (default Authorization)", extraHeaderName) {
                        extraHeaderName = it
                        probe = null
                        error = ""
                    }
                    McpField("Header value (e.g. Bearer your-token)", extraHeaderValue, secret = true) {
                        extraHeaderValue = it
                        probe = null
                        error = ""
                    }
                }
                OutlinedButton(
                    enabled = !checking,
                    onClick = {
                        val (candidate, err) = build(allowMissing = true)
                        if (candidate == null) {
                            error = err.ifBlank { "Fill in the required fields first." }
                        } else {
                            runProbe(candidate)
                        }
                    },
                ) {
                    Text(if (checking) "Checking..." else "Check connection")
                }
                if (checking) {
                    Text("Checking connection...", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                probe?.let { ProbeStatus(it) }
                if (error.isNotBlank()) {
                    Text(
                        sanitizeDisplayText(error, 500),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.error,
                    )
                }
                SettingsHint(
                    "TaskGecko checks the connection before adding. OAuth opens a browser tab where you approve access; " +
                        "tokens are stored encrypted on this phone.",
                )
            }
        },
        confirmButton = {
            Button(enabled = !checking, onClick = { add() }) {
                Text(
                    when {
                        checking -> "Checking..."
                        probe?.kind == McpProbeKind.OAUTH -> "Add & sign in"
                        else -> "Add connector"
                    },
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !checking, onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun CustomAddDialog(
    vm: AgentViewModel,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
    onImported: (McpRegistryServer) -> Unit,
    onAdded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var headerRows by remember {
        mutableStateOf(listOf(McpHeaderEntry("Authorization", "", true)))
    }
    var importUrl by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf("") }
    var probe by remember { mutableStateOf<McpProbeResult?>(null) }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val variables = remember { loadVault(vm) }

    fun buildCandidate(requireName: Boolean): Pair<McpServer?, String> {
        if (requireName && name.trim().isEmpty()) return Pair(null, "Enter a name for this connector.")
        val cleanUrl = McpHttp.normalizeLocal(url.trim())
        if (cleanUrl.isEmpty()) return Pair(null, "Enter the server URL.")
        if (!McpHttp.isAllowedUrl(cleanUrl)) {
            return Pair(null, "Use an HTTPS server URL (HTTP localhost is allowed for development).")
        }
        val cleanRows = ArrayList<McpHeaderEntry>()
        for (row in headerRows) {
            val n = row.name.trim()
            val v = row.value.trim()
            if (n.isEmpty() && v.isEmpty()) continue
            if (n.isEmpty()) return Pair(null, "Enter a name for every header row that has a value.")
            if (v.isEmpty()) continue
            if (n.any { it.isWhitespace() || it == ':' }) {
                return Pair(null, "Header names cannot contain spaces or colons.")
            }
            val missing = unresolvedHeaderVariables(v, variables)
            if (missing.isNotEmpty()) {
                return Pair(
                    null,
                    "No saved value for placeholder " + missing.joinToString(", ") { "\${" + it + "}" } +
                        ". Add it under Settings > AI settings > Personal data first, or type the value directly.",
                )
            }
            cleanRows.add(row.copy(name = n, value = v))
        }
        val server = McpServer(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "Custom connector" },
            url = cleanUrl,
            enabled = true,
        ).withHeaderEntries(cleanRows).sanitized()
        return Pair(server, "")
    }

    fun runProbe() {
        val (candidate, err) = buildCandidate(requireName = false)
        if (candidate == null) {
            error = err
            return
        }
        error = ""
        checking = true
        scope.launch {
            probe = try {
                vm.probeMcpCandidate(candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.e("MCP", "Connection check failed", e)
                McpProbeResult(
                    McpProbeKind.ERROR,
                    friendlyNetworkError(e, "Connection check failed.", "the server"),
                )
            }
            checking = false
        }
    }

    fun add() {
        if (checking) return
        val (candidate, err) = buildCandidate(requireName = true)
        if (candidate == null) {
            error = err
            return
        }
        error = ""
        checking = true
        scope.launch {
            val result = try {
                vm.probeMcpCandidate(candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.e("MCP", "Connection check before adding failed", e)
                McpProbeResult(
                    McpProbeKind.ERROR,
                    friendlyNetworkError(e, "Connection check failed.", "the server"),
                )
            }
            probe = result
            checking = false
            when (result.kind) {
                McpProbeKind.READY -> {
                    vm.addMcpServer(candidate, startSignIn = false, onOpenUrl = onOpenUrl)
                    onAdded()
                }
                McpProbeKind.OAUTH -> {
                    vm.addMcpServer(
                        candidate.copy(oauthAvailable = true),
                        startSignIn = true,
                        onOpenUrl = onOpenUrl,
                    )
                    onAdded()
                }
                else -> Unit
            }
        }
    }

    fun importRegistry() {
        val clean = importUrl.trim()
        if (clean.isEmpty()) {
            importError = "Enter a registry or server.json URL."
            return
        }
        importError = ""
        importing = true
        scope.launch {
            DebugLog.i("MCP", "Registry URL import started")
            try {
                val meta = vm.importMcpRegistryUrl(clean)
                importing = false
                DebugLog.i("MCP", "Registry URL import succeeded")
                onImported(meta)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.e("MCP", "Registry URL import failed", e)
                importing = false
                importError = friendlyNetworkError(e, "Could not import from that URL.", "the registry URL")
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!checking && !importing) onDismiss() },
        title = { Text("Custom connector") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Connect any remote MCP server using Streamable HTTP. Leave headers empty if it needs no key, " +
                        "or if it supports OAuth sign-in.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("Import from registry URL", style = MaterialTheme.typography.titleSmall)
                McpField("server.json or registry API URL", importUrl) {
                    importUrl = it
                    importError = ""
                }
                OutlinedButton(
                    enabled = !checking && !importing && importUrl.isNotBlank(),
                    onClick = { importRegistry() },
                ) {
                    Text(if (importing) "Importing..." else "Import from registry URL")
                }
                if (importError.isNotBlank()) {
                    Text(
                        sanitizeDisplayText(importError, 500),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.error,
                    )
                }
                Text(
                    "Imports a server.json or registry entry that is not listed in search and opens its fields. " +
                        "Only HTTPS Streamable HTTP remotes are accepted.",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                HorizontalDivider()
                McpField("Name", name) {
                    name = it
                    probe = null
                    error = ""
                }
                McpField("Server URL", url) {
                    url = it
                    probe = null
                    error = ""
                }
                HeaderRowsEditor(rows = headerRows) { newRows ->
                    headerRows = newRows
                    probe = null
                    error = ""
                }
                OutlinedButton(enabled = !checking && !importing && url.isNotBlank(), onClick = { runProbe() }) {
                    Text(if (checking) "Checking..." else "Check connection")
                }
                if (checking) {
                    Text("Checking connection...", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                probe?.let { ProbeStatus(it) }
                if (error.isNotBlank()) {
                    Text(
                        sanitizeDisplayText(error, 500),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.error,
                    )
                }
                SettingsHint(
                    "The connection is checked before adding. Only HTTPS URLs are accepted, except HTTP on localhost for " +
                        "development. Header values can use \${name} placeholders from Settings > AI settings > Personal " +
                        "data. A server marked as using OAuth opens a sign-in tab; its tokens stay encrypted on this phone.",
                )
            }
        },
        confirmButton = {
            Button(enabled = !checking && !importing, onClick = { add() }) {
                Text(
                    when {
                        checking -> "Checking..."
                        probe?.kind == McpProbeKind.OAUTH -> "Add & sign in"
                        else -> "Add connector"
                    },
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !checking && !importing, onClick = onDismiss) { Text("Cancel") }
        },
    )
}
