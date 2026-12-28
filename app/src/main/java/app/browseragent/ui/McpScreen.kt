package app.browseragent.ui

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
import app.browseragent.agent.AgentViewModel
import app.browseragent.data.McpServer
import app.browseragent.data.ToolPolicy
import app.browseragent.data.effectiveHeaders
import app.browseragent.mcp.McpHttp
import app.browseragent.mcp.McpInputField
import app.browseragent.mcp.McpProbeKind
import app.browseragent.mcp.McpProbeResult
import app.browseragent.mcp.McpRegistryRemote
import app.browseragent.mcp.McpRegistryServer
import app.browseragent.mcp.buildRegistryServer
import app.browseragent.mcp.inputFields
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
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
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = !multiline,
        maxLines = if (multiline) 4 else 1,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    )
}

@Composable
private fun PolicyChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label) })
}

private fun policyLabel(policy: String): String = when (policy) {
    ToolPolicy.ALWAYS -> "Always allow"
    ToolPolicy.BLOCK -> "Block"
    else -> "Ask"
}

/** One MCP tool as a compact accordion: tap to see its description and permission choices. */
@Composable
private fun McpToolAccordion(
    name: String,
    description: String,
    policy: String,
    onPolicy: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { open = !open }, modifier = Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleSmall,
                    color = cs.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                policyLabel(policy),
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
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
                if (description.isNotBlank()) {
                    Text(description, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    PolicyChip("Always allow", policy == ToolPolicy.ALWAYS) { onPolicy(ToolPolicy.ALWAYS) }
                    PolicyChip("Ask", policy == ToolPolicy.ASK) { onPolicy(ToolPolicy.ASK) }
                    PolicyChip("Block", policy == ToolPolicy.BLOCK) { onPolicy(ToolPolicy.BLOCK) }
                }
            }
        }
    }
}

@Composable
internal fun McpScreen(vm: AgentViewModel, onOpenUrl: (String) -> Unit) {
    var servers by remember { mutableStateOf(vm.store.mcpServers) }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<McpRegistryServer>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf("") }
    var addTarget by remember { mutableStateOf<AddTarget?>(null) }
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme

    LaunchedEffect(vm.mcpRevision) {
        servers = vm.store.mcpServers
    }

    fun persist() {
        val clean = servers.filter { it.name.isNotBlank() && it.url.isNotBlank() }
        servers = clean
        vm.setMcpServers(clean)
    }

    fun setPolicy(serverId: String, tool: String, policy: String) {
        servers = servers.map {
            if (it.id == serverId) it.copy(toolPolicies = it.toolPolicies + (tool to policy)) else it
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
            try {
                val found = vm.searchMcpConnectors(clean)
                results = found
                searched = true
                if (found.isEmpty()) {
                    searchError = "No remote connectors found for \"$clean\". Try another name, or add a custom connector."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                results = emptyList()
                searched = true
                searchError = e.message ?: "Search failed. Check your connection and try again."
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
                    "Remote connectors only: Browser Agent checks the connection before adding. " +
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
                    SettingsNote(searchError, isError = true)
                }
                if (results.isNotEmpty()) {
                    HorizontalDivider()
                    Text(
                        "Remote results (" + results.size + ")",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    for (server in results) {
                        val remote = server.remotes.firstOrNull()
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.Top) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            server.title.ifBlank { server.registryName.substringAfterLast('/') },
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            server.registryName + if (server.version.isNotBlank()) " \u00b7 v" + server.version else "",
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
                                if (server.description.isNotBlank()) {
                                    Text(
                                        server.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (remote != null) {
                                    Text(
                                        "Remote \u00b7 " + McpHttp.hostOf(remote.url) +
                                            if (server.remotes.size > 1) " \u00b7 " + server.remotes.size + " endpoints" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.primary,
                                    )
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
            "Tap a tool to choose Always allow, Ask or Block. Save and test to load tools.",
            "open_in_app",
            "\u2197",
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsHint(
                    "Local stdio servers cannot run on a phone. Connectors are third-party services: the AI only sends them " +
                        "the arguments of tools you allow. OAuth tokens are stored encrypted on this device and are not put in backups.",
                )
                if (vm.mcpOauthBusy != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = cs.primaryContainer.copy(alpha = 0.6f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                vm.mcpOauthMessage.ifBlank { "Waiting for sign-in in the browser tab..." },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            TextButton(onClick = { vm.cancelMcpOAuth() }) { Text("Cancel sign-in") }
                        }
                    }
                } else if (vm.mcpOauthMessage.isNotBlank()) {
                    SettingsNote(vm.mcpOauthMessage)
                }
                if (servers.isEmpty()) {
                    Text(
                        "No connectors yet. Search above or add a custom connector.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                for (s in servers) {
                    key(s.id) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            s.name.ifBlank { "New connector" },
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (s.registryName.isNotBlank()) {
                                            Text(
                                                s.registryName,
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
                                if (s.description.isNotBlank()) {
                                    Text(
                                        s.description,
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
                                McpField("Header name", s.headerName) { v ->
                                    servers = servers.map { if (it.id == s.id) it.copy(headerName = v) else it }
                                }
                                McpField("Header value (e.g. Bearer your-token)", s.headerValue, secret = true) { v ->
                                    servers = servers.map { if (it.id == s.id) it.copy(headerValue = v) else it }
                                }
                                if (s.extraHeaders.isNotEmpty()) {
                                    Text(
                                        "Additional headers: " + s.extraHeaders.entries.joinToString(", ") { it.key },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant,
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
                                if (err != null) {
                                    Text(
                                        err,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.error,
                                    )
                                }
                                val manualAuth = s.effectiveHeaders().keys.any {
                                    it.equals("Authorization", ignoreCase = true)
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
                                } else if (!busy && !manualAuth && shouldOfferOAuth(s, err)) {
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
                                    HorizontalDivider()
                                    Text("Tools", style = MaterialTheme.typography.titleSmall)
                                    if (tools.isEmpty()) {
                                        Text("No tools were found.", style = MaterialTheme.typography.bodySmall)
                                    }
                                    for (t in tools) {
                                        key(t.name) {
                                            McpToolAccordion(
                                                name = t.name,
                                                description = t.description,
                                                policy = s.toolPolicies[t.name] ?: ToolPolicy.defaultFor(t.readOnly),
                                            ) { value -> setPolicy(s.id, t.name, value) }
                                        }
                                    }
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
                    Text(vm.mcpStatus, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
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
                    servers = vm.store.mcpServers
                },
            )
            AddTarget.Custom -> CustomAddDialog(
                vm = vm,
                onOpenUrl = onOpenUrl,
                onDismiss = { addTarget = null },
                onAdded = {
                    addTarget = null
                    servers = vm.store.mcpServers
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
            Text(result.message, style = MaterialTheme.typography.bodySmall, color = tint)
        }
    }
}

@Composable
private fun RegistryInputField(field: McpInputField, value: String, onChange: (String) -> Unit) {
    val label = field.label + if (!field.required && !field.secret) " (optional)" else ""
    McpField(label, value, secret = field.secret, onChange = onChange)
    if (field.description.isNotBlank()) {
        Text(
            field.description,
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
    val fields = remember(remote) { remote.inputFields() }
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
            } catch (e: Exception) {
                McpProbeResult(McpProbeKind.ERROR, e.message ?: "Connection check failed.")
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
        val (candidate, _) = build(allowMissing = true)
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
            } catch (e: Exception) {
                McpProbeResult(McpProbeKind.ERROR, e.message ?: "Connection check failed.")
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
        title = { Text(meta.title.ifBlank { meta.registryName.substringAfterLast('/') }) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    meta.registryName + if (meta.version.isNotBlank()) " \u00b7 v" + meta.version else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                if (meta.description.isNotBlank()) {
                    Text(meta.description, style = MaterialTheme.typography.bodySmall)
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
                                label = { Text((i + 1).toString() + ". " + McpHttp.hostOf(meta.remotes[i].url)) },
                            )
                        }
                    }
                }
                Text(
                    "Remote Streamable HTTP \u00b7 " + McpHttp.hostOf(remote.url),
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
                    Text(error, style = MaterialTheme.typography.bodySmall, color = cs.error)
                }
                SettingsHint(
                    "Browser Agent checks the connection before adding. OAuth opens a browser tab where you approve access; " +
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
    onAdded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var headerName by remember { mutableStateOf("Authorization") }
    var headerValue by remember { mutableStateOf("") }
    var extraText by remember { mutableStateOf("") }
    var probe by remember { mutableStateOf<McpProbeResult?>(null) }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    fun buildCandidate(requireName: Boolean): Pair<McpServer?, String> {
        if (requireName && name.trim().isEmpty()) return Pair(null, "Enter a name for this connector.")
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return Pair(null, "Enter the server URL.")
        if (!McpHttp.isAllowedUrl(cleanUrl)) {
            return Pair(null, "Use an HTTPS server URL (HTTP localhost is allowed for development).")
        }
        val extra = LinkedHashMap<String, String>()
        for (rawLine in extraText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val idx = line.indexOf(':')
            if (idx <= 0 || idx == line.lastIndex) {
                return Pair(null, "Extra headers must be written as Name: value, one per line.")
            }
            val n = line.substring(0, idx).trim()
            val v = line.substring(idx + 1).trim()
            if (n.isEmpty() || v.isEmpty()) {
                return Pair(null, "Extra headers must be written as Name: value, one per line.")
            }
            extra[n] = v
        }
        val server = McpServer(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "Custom connector" },
            url = cleanUrl,
            headerName = headerName.trim().ifBlank { "Authorization" },
            headerValue = headerValue.trim(),
            enabled = true,
            extraHeaders = extra,
        )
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
            } catch (e: Exception) {
                McpProbeResult(McpProbeKind.ERROR, e.message ?: "Connection check failed.")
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
            } catch (e: Exception) {
                McpProbeResult(McpProbeKind.ERROR, e.message ?: "Connection check failed.")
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

    AlertDialog(
        onDismissRequest = { if (!checking) onDismiss() },
        title = { Text("Custom connector") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Connect any remote MCP server using Streamable HTTP. Leave the header value empty if it needs no key, " +
                        "or if it supports OAuth sign-in.",
                    style = MaterialTheme.typography.bodySmall,
                )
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
                McpField("Header name", headerName) {
                    headerName = it
                    probe = null
                    error = ""
                }
                McpField("Header value (e.g. Bearer your-token)", headerValue, secret = true) {
                    headerValue = it
                    probe = null
                    error = ""
                }
                McpField("Extra headers (Name: value per line)", extraText, multiline = true) {
                    extraText = it
                    probe = null
                    error = ""
                }
                OutlinedButton(enabled = !checking && url.isNotBlank(), onClick = { runProbe() }) {
                    Text(if (checking) "Checking..." else "Check connection")
                }
                if (checking) {
                    Text("Checking connection...", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                probe?.let { ProbeStatus(it) }
                if (error.isNotBlank()) {
                    Text(error, style = MaterialTheme.typography.bodySmall, color = cs.error)
                }
                SettingsHint(
                    "The connection is checked before adding. Only HTTPS URLs are accepted, except HTTP on localhost for " +
                        "development. A server marked as using OAuth opens a sign-in tab; its tokens stay encrypted on this phone.",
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
