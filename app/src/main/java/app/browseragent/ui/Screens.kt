package app.browseragent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.browseragent.agent.AgentViewModel
import app.browseragent.data.McpServer
import app.browseragent.data.ModelAlias
import app.browseragent.data.Provider
import app.browseragent.data.Route
import app.browseragent.data.ToolPolicy
import java.util.UUID

@Composable
private fun Field(
    label: String,
    value: String,
    secret: Boolean = false,
    done: Boolean = false,
    onChange: (String) -> Unit,
) {
    val kb = if (done) formDone() else formNext()
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = kb.options,
        keyboardActions = kb.actions,
    )
}

private data class AliasEdit(val id: String, val name: String, val routes: String)

@Composable
internal fun ProvidersScreen(vm: AgentViewModel) {
    var providers by remember { mutableStateOf(vm.store.providers) }
    var aliasEdits by remember {
        mutableStateOf(
            vm.store.aliases.map { a ->
                AliasEdit(
                    UUID.randomUUID().toString(),
                    a.name,
                    a.routes.joinToString("\n") { r -> r.provider + ": " + r.model },
                )
            },
        )
    }
    var saved by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme

    SettingsPage {
        SettingsSection(
            "Providers",
            "Any OpenAI-compatible API. Keys are stored encrypted on this device; use models that support tool calling. " +
                "An embedding model is optional and only needed for Ask AI RAG Vector search.",
            "key",
            "\ud83d\udd11",
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (p in providers) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Field("Name", p.name) { v ->
                                providers = providers.map { if (it.id == p.id) it.copy(name = v) else it }
                                saved = false
                            }
                            Field("Base URL", p.baseUrl) { v ->
                                providers = providers.map { if (it.id == p.id) it.copy(baseUrl = v) else it }
                                saved = false
                            }
                            Field("API key", p.apiKey, secret = true, done = true) { v ->
                                providers = providers.map { if (it.id == p.id) it.copy(apiKey = v) else it }
                                saved = false
                            }
                            Field("Embedding model (optional)", p.embeddingModel) { v ->
                                providers = providers.map {
                                    if (it.id == p.id) it.copy(embeddingModel = v.trim()) else it
                                }
                                saved = false
                            }
                            SettingsHint(
                                "Used by Ask AI RAG Vector search. For example text-embedding-3-small (OpenAI), " +
                                    "gemini-embedding-001 (Google) or nomic-embed-text (Ollama). Leave empty to skip this provider.",
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(
                                    onClick = {
                                        providers = providers.filter { it.id != p.id }
                                        saved = false
                                    },
                                ) {
                                    AppIcon("delete_bin", size = 16.dp, fallback = "\ud83d\uddd1")
                                    Spacer(Modifier.width(4.dp))
                                    Text("Delete provider")
                                }
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = {
                        providers = providers + Provider(UUID.randomUUID().toString(), "", "https://")
                        saved = false
                    },
                ) {
                    AppIcon("new_tab", size = 18.dp, fallback = "+")
                    Spacer(Modifier.width(6.dp))
                    Text("Add provider")
                }
                OutlinedButton(
                    enabled = !vm.embeddingTesting,
                    onClick = { vm.testEmbeddings(providers) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    AppIcon("sparkles", size = 18.dp, fallback = "\u2728")
                    Spacer(Modifier.width(6.dp))
                    Text(if (vm.embeddingTesting) "Testing embedding models..." else "Test embedding models")
                }
                if (vm.embeddingTestStatus.isNotBlank()) {
                    SettingsNote(vm.embeddingTestStatus)
                }
            }
        }

        SettingsSection(
            "Models",
            "Each model is tried route by route until one works (429 or errors fall through to the next).",
            "extension",
            "\ud83e\udde9",
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsHint("One route per line, written as  Provider: model-id")
                for (e in aliasEdits) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Field("Model name", e.name) { v ->
                                aliasEdits = aliasEdits.map { if (it.id == e.id) it.copy(name = v) else it }
                                saved = false
                            }
                            OutlinedTextField(
                                value = e.routes,
                                onValueChange = { v ->
                                    aliasEdits = aliasEdits.map { if (it.id == e.id) it.copy(routes = v) else it }
                                    saved = false
                                },
                                label = { Text("Routes (Provider: model-id)") },
                                minLines = 3,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(
                                    onClick = {
                                        aliasEdits = aliasEdits.filter { it.id != e.id }
                                        saved = false
                                    },
                                ) {
                                    AppIcon("delete_bin", size = 16.dp, fallback = "\ud83d\uddd1")
                                    Spacer(Modifier.width(4.dp))
                                    Text("Delete model")
                                }
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = {
                        aliasEdits = aliasEdits + AliasEdit(UUID.randomUUID().toString(), "", "")
                        saved = false
                    },
                ) {
                    AppIcon("new_tab", size = 18.dp, fallback = "+")
                    Spacer(Modifier.width(6.dp))
                    Text("Add model")
                }
                Button(
                    onClick = {
                        val cleanProviders = providers.filter { it.name.isNotBlank() && it.baseUrl.isNotBlank() }
                        val cleanAliases = aliasEdits.filter { it.name.isNotBlank() }.map { e ->
                            ModelAlias(
                                e.name.trim(),
                                e.routes.lines().mapNotNull { line ->
                                    val i = line.indexOf(':')
                                    if (i <= 0) {
                                        null
                                    } else {
                                        val r = Route(line.substring(0, i).trim(), line.substring(i + 1).trim())
                                        if (r.model.isEmpty()) null else r
                                    }
                                },
                            )
                        }
                        vm.saveSettings(cleanProviders, cleanAliases)
                        saved = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    AppIcon("save", size = 18.dp, fallback = "\ud83d\udcbe")
                    Spacer(Modifier.width(6.dp))
                    Text("Save")
                }
                SettingsNote(if (saved) "Saved." else "")
            }
        }
    }
}
