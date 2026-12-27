package app.browseragent.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.browseragent.agent.AgentViewModel
import app.browseragent.data.Chat
import app.browseragent.data.ChatTransfer
import app.browseragent.data.ChatTransferException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Handles picking a file and reporting the result of an AI chat import or export. */
@Stable
internal class ChatTransferState internal constructor() {
    var busy by mutableStateOf(false)
    internal set

    /** The result message to show in a dialog, or null when there is nothing to report. */
    var message by mutableStateOf<String?>(null)
        internal set
    var messageIsError by mutableStateOf(false)
        internal set

    internal var exportJsonAction: (List<Chat>, String) -> Unit = { _, _ -> }
    internal var exportMarkdownAction: (List<Chat>, String) -> Unit = { _, _ -> }
    internal var importAction: () -> Unit = {}

    fun exportJson(chats: List<Chat>, name: String) = exportJsonAction(chats, name)
    fun exportMarkdown(chats: List<Chat>, name: String) = exportMarkdownAction(chats, name)
    fun importChats() = importAction()

    fun fail(text: String) {
        messageIsError = true
        message = text
    }
}

private class PendingExport(val bytes: ByteArray, val fileName: String)

/**
 * Registers the Android file pickers for chat import/export. Export writes JSON (lossless and
 * importable again) or Markdown (readable). Import reads a JSON export of one or many chats.
 */
@Composable
internal fun rememberChatTransfer(vm: AgentViewModel): ChatTransferState {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember { ChatTransferState() }
    var pending by remember { mutableStateOf<PendingExport?>(null) }

    val saveToUri: (Uri?) -> Unit = { uri ->
        val p = pending
        pending = null
        state.busy = false
        if (uri == null || p == null) {
            // The picker was closed without choosing a place.
        } else {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openOutputStream(uri)?.use { it.write(p.bytes) }
                            ?: error("no output")
                    }.isSuccess
                }
                if (ok) {
                    state.messageIsError = false
                    state.message = "Saved " + p.fileName + "."
                } else {
                    state.fail("The chat file could not be saved.")
                }
            }
        }
    }

    val saveJson = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri -> saveToUri(uri) }
    val saveMarkdown = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri -> saveToUri(uri) }

    val openFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        state.busy = true
        state.message = null
        scope.launch {
            try {
                val chats = withContext(Dispatchers.Default) {
                    val bytes = readLimited(ctx, uri, ChatTransfer.MAX_IMPORT_BYTES)
                    val text = bytes.toString(Charsets.UTF_8)
                    ChatTransfer.parseImport(text)
                }
                if (vm.currentChatIsPrivate) {
                    state.fail(
                        "Chats cannot be imported in a private tab because imported chats are saved. " +
                            "Open a normal tab and try again.",
                    )
                } else {
                    val added = vm.importChats(chats)
                    if (added > 0) {
                        state.messageIsError = false
                        state.message = "Imported " + added + " chat" + (if (added == 1) "" else "s") + "."
                    } else {
                        state.fail("No chats were imported. The file had no usable messages.")
                    }
                }
            } catch (e: ChatTransferException) {
                state.fail(e.message ?: "This chat file could not be imported.")
            } catch (e: Exception) {
                state.fail("This chat file could not be imported: " + (e.message ?: e.javaClass.simpleName))
            } finally {
                state.busy = false
            }
        }
    }

    state.exportJsonAction = { chats, name ->
        if (!state.busy) {
            if (chats.isEmpty()) {
                state.fail("There are no chats to export.")
            } else {
                state.busy = true
                state.message = null
                // Encoding a large history can take a moment, so do it off the main thread. The
                // picker is launched back on the main thread once the bytes are ready.
                scope.launch {
                    val p = withContext(Dispatchers.Default) {
                        runCatching {
                            PendingExport(
                                ChatTransfer.toJsonAll(chats).toByteArray(Charsets.UTF_8),
                                safeFileName(name) + ".json",
                            )
                        }.getOrNull()
                    }
                    if (p == null) {
                        state.busy = false
                        state.fail("The chats could not be exported.")
                    } else {
                        pending = p
                        saveJson.launch(p.fileName)
                    }
                }
            }
        }
    }
    state.exportMarkdownAction = { chats, name ->
        if (!state.busy) {
            if (chats.isEmpty()) {
                state.fail("There are no chats to export.")
            } else {
                state.busy = true
                state.message = null
                scope.launch {
                    val p = withContext(Dispatchers.Default) {
                        runCatching {
                            val text = if (chats.size == 1) {
                                ChatTransfer.toMarkdown(chats[0])
                            } else {
                                chats.joinToString("\n\n---\n\n") { ChatTransfer.toMarkdown(it) }
                            }
                            PendingExport(
                                text.toByteArray(Charsets.UTF_8),
                                safeFileName(name) + ".md",
                            )
                        }.getOrNull()
                    }
                    if (p == null) {
                        state.busy = false
                        state.fail("The chats could not be exported.")
                    } else {
                        pending = p
                        saveMarkdown.launch(p.fileName)
                    }
                }
            }
        }
    }
    state.importAction = {
        if (!state.busy) {
            if (vm.currentChatIsPrivate) {
                state.fail(
                    "Chats cannot be imported in a private tab because imported chats are saved. " +
                        "Open a normal tab and try again.",
                )
            } else {
                state.message = null
                openFile.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        }
    }
    return state
}

private fun readLimited(ctx: Context, uri: Uri, max: Int): ByteArray {
    val input = ctx.contentResolver.openInputStream(uri)
        ?: throw ChatTransferException("The file could not be read.")
    input.use { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > max) {
                val mb = max / (1024 * 1024)
                throw ChatTransferException("The file is too large. Chat import files can be at most $mb MB.")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

private fun safeFileName(raw: String): String {
    val cleaned = raw.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim()
    return cleaned.take(60).ifBlank { "browser-agent-chats" }
}

/** Lets the user choose between a lossless JSON export and a readable Markdown export. */
@Composable
internal fun ChatExportFormatDialog(
    title: String,
    onDismiss: () -> Unit,
    onJson: () -> Unit,
    onMarkdown: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ExportFormatRow(
                    title = "JSON (backup)",
                    subtitle = "Keeps everything, including thoughts, tool details and routes. Can be imported again.",
                    onClick = onJson,
                )
                ExportFormatRow(
                    title = "Markdown",
                    subtitle = "Readable text with collapsible thoughts, tool calls and details (routes).",
                    onClick = onMarkdown,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ExportFormatRow(title: String, subtitle: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = cs.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ChatTransferResultDialog(state: ChatTransferState) {
    val text = state.message ?: return
    AlertDialog(
        onDismissRequest = { state.message = null },
        title = { Text(if (state.messageIsError) "Could not transfer chats" else "AI chats") },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = { state.message = null }) { Text("OK") }
        },
    )
}

/** Import/export buttons shared by the chat history sheet and the full Chats page. */
@Composable
internal fun ChatTransferButtons(
    state: ChatTransferState,
    chats: List<Chat>,
    modifier: Modifier = Modifier,
) {
    var formatDialog by remember { mutableStateOf(false) }
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = { state.importChats() },
            enabled = !state.busy,
            modifier = Modifier.weight(1f),
        ) {
            AppIcon("download", size = 17.dp, fallback = "\u21e9")
            Spacer(Modifier.width(5.dp))
            Text("Import chats")
        }
        TextButton(
            onClick = {
                if (chats.isEmpty()) state.fail("There are no chats to export.")
                else formatDialog = true
            },
            enabled = !state.busy,
            modifier = Modifier.weight(1f),
        ) {
            AppIcon("share", size = 17.dp, fallback = "\u2197")
            Spacer(Modifier.width(5.dp))
            Text("Export all")
        }
    }
    if (formatDialog) {
        ChatExportFormatDialog(
            title = "Export all chats",
            onDismiss = { formatDialog = false },
            onJson = {
                formatDialog = false
                state.exportJson(chats, "browser-agent-chats")
            },
            onMarkdown = {
                formatDialog = false
                state.exportMarkdown(chats, "browser-agent-chats")
            },
        )
    }
}
