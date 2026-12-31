package app.taskgecko.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.taskgecko.agent.AgentViewModel
import app.taskgecko.agent.Kind
import app.taskgecko.agent.LogEntry
import app.taskgecko.agent.PdfHub
import app.taskgecko.agent.VideoHub
import app.taskgecko.data.DebugLog
import app.taskgecko.data.sanitizeDisplayText

private enum class AiSheet { HISTORY, PROJECTS, MEMORY }

@Composable
internal fun AiPanel(
    vm: AgentViewModel,
    modifier: Modifier,
    onClose: () -> Unit,
    onResize: (Float) -> Unit = {},
    atBottom: Boolean = true,
    onSetupAi: () -> Unit = {},
    initialInput: String? = null,
    onInitialInputConsumed: () -> Unit = {},
) {
    var input by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { DebugLog.i("AI", "Panel opened (entries=" + vm.entries.size + ")") }
    // A starter prompt from the home screen widget is put in the input ready to edit and send.
    LaunchedEffect(initialInput) {
        if (!initialInput.isNullOrBlank()) {
            input = initialInput
            onInitialInputConsumed()
        }
    }
    var menuOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    var drawerOpen by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<AiSheet?>(null) }
    var exportChatDialog by remember { mutableStateOf(false) }
    var inspectEntry by remember { mutableStateOf<LogEntry?>(null) }
    val transfer = rememberChatTransfer(vm)
    BackHandler(enabled = sheet != null) { sheet = null }
    // Index of the message that is being edited (-1: none) and its text.
    var editing by remember { mutableStateOf(-1) }
    var editText by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val clipboard = LocalClipboardManager.current
    val ctx = LocalContext.current
    // Rebuilt on every change: an edited message keeps the list size, so it must not be cached by size.
    val groups = groupEntries(vm.entries.toList())
    val opened = remember { mutableStateMapOf<Int, Boolean>() }
    val enabled = vm.prefs.agentEnabled
    val cs = MaterialTheme.colorScheme
    val streamLen = vm.streamingReasoning.length + vm.streamingText.length

    fun copy(text: String) {
        clipboard.setText(AnnotatedString(text))
        Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(vm.entries.size, vm.streaming, streamLen) {
        if (editing < 0) {
            val count = groups.size + (if (vm.streaming) 1 else 0)
            if (count > 0) {
                // The trailing Retry item is at index count, so this keeps the newest streamed
                // lines in view as the reply grows. A layout change can briefly make the index
                // invalid, so a failed scroll is ignored instead of closing the panel.
                runCatching {
                    if (vm.streaming) listState.scrollToItem(count)
                    else listState.animateScrollToItem(count)
                }
            }
        }
    }

    Surface(
        modifier = modifier.blockPointerLeaks(),
        shape = if (atBottom) {
            RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        } else {
            RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)
        },
        color = cs.surface,
        tonalElevation = 3.dp,
        shadowElevation = 12.dp,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            cs.primaryContainer.copy(alpha = 0.28f),
                            cs.surface,
                            cs.surfaceContainerLow,
                        ),
                    ),
                ),
        ) {
            // Catches taps on empty parts of the panel so they never reach the page beneath it.
            Box(
                Modifier
                    .matchParentSize()
                    .blockPointerLeaks(),
            )
            Column(Modifier.fillMaxSize()) {
                if (atBottom) AiPanelResizeGrip(atBottom, onResize)
                // ---------------------------------------------------------------- header
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        IconButton(onClick = { drawerOpen = true }) {
                            AppIcon(
                                "menu",
                                size = 22.dp,
                                fallback = "\u2630",
                                contentDescription = "AI chat menu",
                            )
                        }
                        DropdownMenu(expanded = drawerOpen, onDismissRequest = { drawerOpen = false }) {
                            MenuRow("New chat", icon = "new_chat", iconFallback = "+") {
                                drawerOpen = false
                                editing = -1
                                sheet = null
                                vm.newChat()
                            }
                            MenuRow("Chat history", icon = "chat_history", iconFallback = "\ud83d\udcac") {
                                drawerOpen = false
                                editing = -1
                                sheet = AiSheet.HISTORY
                            }
                            MenuRow("Projects", icon = "project", iconFallback = "\ud83d\udcc1") {
                                drawerOpen = false
                                editing = -1
                                sheet = AiSheet.PROJECTS
                            }
                            MenuRow("Long-term memory", icon = "save", iconFallback = "\ud83e\udde0") {
                                drawerOpen = false
                                editing = -1
                                sheet = AiSheet.MEMORY
                            }
                            HorizontalDivider()
                            MenuRow(
                                "Share my activity with AI",
                                checked = vm.prefs.shareActivity,
                                icon = "share",
                                iconFallback = "\u2197",
                            ) {
                                drawerOpen = false
                                vm.prefs.chooseShareActivity(!vm.prefs.shareActivity)
                            }
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            "AI chat",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Box {
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { menuOpen = true }
                                    .padding(horizontal = 3.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val projectName = vm.currentProjectId?.let { id ->
                                    vm.memories.project(id)?.name
                                }
                                Text(
                                    (vm.activeAlias ?: "No model") +
                                        (if (projectName != null) "  \u00b7  " + projectName else ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                AppIcon("chevron-down", size = 13.dp, tint = cs.primary, fallback = "\u25be")
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                vm.aliases.forEach { a ->
                                    MenuRow(a.name, icon = "sparkles", iconFallback = "\u2728") {
                                        vm.setActive(a.name)
                                        menuOpen = false
                                    }
                                }
                            }
                        }
                    }
                    if (vm.running) {
                        TextButton(onClick = { if (vm.paused) vm.resume() else vm.pause() }) {
                            AppIcon(
                                if (vm.paused) "resume" else "pause",
                                size = 16.dp,
                                fallback = if (vm.paused) "\u23f5" else "\u23f8",
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (vm.paused) "Resume" else "Pause")
                        }
                    }
                    Box {
                        TextButton(onClick = { moreOpen = true }) {
                            AppIcon(
                                "more-vertical",
                                size = 20.dp,
                                fallback = "\u22ee",
                                contentDescription = "More options",
                            )
                        }
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            MenuRow("Copy all", icon = "copy") {
                                moreOpen = false
                                copy(chatText(vm.entries))
                            }
                            MenuRow("New chat", icon = "new_chat") {
                                moreOpen = false
                                editing = -1
                                sheet = null
                                vm.newChat()
                            }
                            MenuRow("Export chat\u2026", icon = "share", iconFallback = "\u2197") {
                                moreOpen = false
                                if (vm.currentChatIsPrivate) {
                                    transfer.fail(
                                        "Private-tab chats are not exported. Open a normal tab to export a chat.",
                                    )
                                } else if (vm.currentChatSnapshot() == null) {
                                    transfer.fail("This chat has no messages to export.")
                                } else {
                                    exportChatDialog = true
                                }
                            }
                            MenuRow("Import chats", icon = "download", iconFallback = "\u21e9") {
                                moreOpen = false
                                transfer.importChats()
                            }
                            MenuRow(
                                "Share my activity with AI",
                                checked = vm.prefs.shareActivity,
                                icon = "share",
                                iconFallback = "\u2197",
                            ) {
                                moreOpen = false
                                vm.prefs.chooseShareActivity(!vm.prefs.shareActivity)
                            }
                        }
                    }
                    IconButton(onClick = onClose) {
                        AppIcon(
                            "close",
                            size = 18.dp,
                            fallback = "\u2715",
                            contentDescription = "Close AI chat",
                        )
                    }
                }
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

                if (sheet != null) {
                    when (sheet) {
                        AiSheet.HISTORY -> AiChatHistorySheet(
                            vm = vm,
                            transfer = transfer,
                            onBack = { sheet = null },
                            onOpened = { sheet = null; editing = -1 },
                        )
                        AiSheet.PROJECTS -> AiProjectsSheet(
                            vm = vm,
                            onBack = { sheet = null },
                            onCloseSheet = { sheet = null; editing = -1 },
                        )
                        AiSheet.MEMORY -> AiMemorySheet(vm, onBack = { sheet = null })
                        null -> {}
                    }
                } else {
                // What the conversation is about, so the chosen video or PDF stays visible while
                // the AI works and after it answers. It can be cleared here.
                val video = VideoHub.current
                val pdf = PdfHub.current
                if (video != null || pdf != null) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (video != null) {
                            ContextChip(
                                label = "Video",
                                icon = "video",
                                iconFallback = "\u25b6",
                                title = video.title.ifBlank { hostOf(video.url).ifBlank { "Video" } },
                                clearDescription = "Clear video",
                                onClear = { VideoHub.clear() },
                            )
                        }
                        if (pdf != null) {
                            ContextChip(
                                label = "PDF",
                                icon = "pdf",
                                iconFallback = "\u25a4",
                                title = pdf.title.ifBlank { hostOf(pdf.url).ifBlank { "PDF" } },
                                clearDescription = "Clear PDF",
                                onClear = { PdfHub.clear() },
                            )
                        }
                    }
                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
                }

                if (!enabled) {
                    EmptyState(
                        icon = "sparkles",
                        title = "The AI assistant is turned off",
                        message = "Turn it on in Settings > AI settings > Behaviour & privacy.",
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                } else if (!vm.aiConfigured) {
                    Box(
                        Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            EmptyState(
                                icon = "key",
                                title = "Set up an AI provider",
                                message = "No AI provider is set up yet. Add a provider, API key and model in " +
                                    "Settings > AI settings > Providers & models. The browser works normally " +
                                    "without the AI.",
                            )
                            Button(
                                onClick = onSetupAi,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                            ) {
                                AppIcon("setting", size = 18.dp, fallback = "\u2699")
                                Spacer(Modifier.width(6.dp))
                                Text("Open AI settings")
                            }
                            Spacer(Modifier.height(18.dp))
                        }
                    }
                } else {
                    if (vm.entries.isEmpty()) {
                        EmptyChat(Modifier.weight(1f).fillMaxWidth()) { vm.send(it) }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(groups) { g ->
                                when (g) {
                                    is ChatItem.Msg -> Bubble(
                                        e = g.e,
                                        busy = vm.running,
                                        editing = editing == g.index,
                                        editText = editText,
                                        onEditText = { editText = it },
                                        onStartEdit = {
                                            editing = g.index
                                            editText = g.e.text
                                        },
                                        onCancel = { editing = -1 },
                                        onSave = {
                                            if (g.e.kind == Kind.USER) {
                                                vm.editAndResend(g.index, editText)
                                            } else {
                                                vm.editText(g.index, editText)
                                            }
                                            editing = -1
                                        },
                                        onCopy = { copy(it) },
                                        onInspect = { inspectEntry = it },
                                    )
                                    is ChatItem.Steps -> {
                                        val isLast = g === groups.last()
                                        val open = opened[g.start] ?: (isLast && vm.running)
                                        val active = isLast && vm.running && !vm.streaming
                                        StepsGroup(g.lines, open, active, vm.paused) {
                                            opened[g.start] = !open
                                        }
                                    }
                                }
                            }
                            if (vm.streaming) {
                                item(key = "streaming-reply") {
                                    StreamingReply(
                                        sanitizeDisplayText(vm.streamingReasoning, 200_000),
                                        sanitizeDisplayText(vm.streamingText, 200_000),
                                        vm.paused,
                                        vm.deepThinkOn,
                                    )
                                }
                            }
                            item {
                                if (!vm.running && vm.entries.any { it.kind == Kind.USER }) {
                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        TextButton(
                                            onClick = {
                                                editing = -1
                                                vm.retryLast()
                                            },
                                        ) {
                                            AppIcon("refresh", size = 16.dp, fallback = "\u21bb")
                                            Spacer(Modifier.width(4.dp))
                                            Text("Retry")
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // ---------------------------------------------------------------- input
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 4.dp),
                        shape = RoundedCornerShape(24.dp),
                        color = cs.surfaceContainerHigh.copy(alpha = 0.94f),
                        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.5f)),
                        tonalElevation = 1.dp,
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            val thinkOn = vm.deepThinkOn
                            val thinkSupported = vm.deepThinkSupported
                            val chipTint = when {
                                !thinkSupported -> cs.onSurfaceVariant.copy(alpha = 0.5f)
                                thinkOn -> cs.primary
                                else -> cs.onSurfaceVariant
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(start = 8.dp, end = 10.dp, top = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (thinkOn) cs.primaryContainer else Color.Transparent)
                                        .border(
                                            1.dp,
                                            when {
                                                !thinkSupported -> cs.outlineVariant.copy(alpha = 0.35f)
                                                thinkOn -> cs.primary.copy(alpha = 0.6f)
                                                else -> cs.outlineVariant.copy(alpha = 0.65f)
                                            },
                                            RoundedCornerShape(50),
                                        )
                                        .clickable(
                                            enabled = thinkSupported,
                                            onClickLabel = if (thinkOn) "Turn DeepThink off" else "Turn DeepThink on",
                                        ) { vm.toggleDeepThink() }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AppIcon(
                                        "deepthink",
                                        size = 15.dp,
                                        tint = chipTint,
                                        fallback = "\u25c7",
                                        contentDescription = when {
                                            !thinkSupported -> "DeepThink is not supported by this model"
                                            thinkOn -> "DeepThink on"
                                            else -> "DeepThink off"
                                        },
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        "DeepThink",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (thinkOn) FontWeight.SemiBold else FontWeight.Medium,
                                        color = chipTint,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = if (thinkOn) cs.primary.copy(alpha = 0.18f)
                                            else cs.onSurfaceVariant.copy(alpha = 0.12f),
                                    ) {
                                        Text(
                                            if (thinkOn) "On" else "Off",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = chipTint,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    when {
                                        !thinkSupported -> "Not supported by this model"
                                        thinkOn -> "Reasoning appears in its own card"
                                        else -> "Ask the model to think deeper"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                OutlinedTextField(
                                    value = input,
                                    onValueChange = { input = it },
                                    modifier = Modifier.weight(1f),
                                    placeholder = {
                                        Text(
                                            "Ask or tell the AI what to do",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    maxLines = 4,
                                    shape = RoundedCornerShape(20.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = Color.Transparent,
                                        unfocusedContainerColor = Color.Transparent,
                                        focusedBorderColor = Color.Transparent,
                                        unfocusedBorderColor = Color.Transparent,
                                    ),
                                )
                                Spacer(Modifier.width(4.dp))
                                if (vm.running) {
                                    Button(
                                        onClick = { vm.stop() },
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    ) {
                                        AppIcon("close", size = 16.dp, fallback = "\u25a0")
                                        Spacer(Modifier.width(4.dp))
                                        Text("Stop")
                                    }
                                } else {
                                    Button(
                                        onClick = {
                                            if (input.isNotBlank()) {
                                                vm.send(input.trim())
                                                input = ""
                                            }
                                        },
                                        enabled = input.isNotBlank(),
                                        shape = CircleShape,
                                        contentPadding = PaddingValues(0.dp),
                                        modifier = Modifier.size(44.dp),
                                    ) {
                                        AppIcon("arrow-forward", size = 20.dp, fallback = "\u27a4", contentDescription = "Send")
                                    }
                                }
                            }
                        }
                    }
                }

                }
                if (!atBottom) AiPanelResizeGrip(atBottom, onResize)
            }
        }
    }
    if (exportChatDialog) {
        ChatExportFormatDialog(
            title = "Export this chat",
            onDismiss = { exportChatDialog = false },
            onJson = {
                exportChatDialog = false
                val snapshot = vm.currentChatSnapshot()
                if (snapshot == null) {
                    transfer.fail("This chat has no messages to export.")
                } else {
                    transfer.exportJson(listOf(snapshot), snapshot.title.ifBlank { "taskgecko-chat" })
                }
            },
            onMarkdown = {
                exportChatDialog = false
                val snapshot = vm.currentChatSnapshot()
                if (snapshot == null) {
                    transfer.fail("This chat has no messages to export.")
                } else {
                    transfer.exportMarkdown(listOf(snapshot), snapshot.title.ifBlank { "taskgecko-chat" })
                }
            },
        )
    }
    inspectEntry?.let { entry ->
        InspectEntryDialog(
            entry = entry,
            onDismiss = { inspectEntry = null },
            onCopy = { copy(it) },
        )
    }
    ChatTransferResultDialog(transfer)
}

/** The drag handle at the free edge of the AI panel; dragging it makes the panel taller or shorter. */
@Composable
private fun AiPanelResizeGrip(atBottom: Boolean, onResize: (Float) -> Unit) {
    val density = LocalDensity.current
    val cs = MaterialTheme.colorScheme
    val resizeCallback = rememberUpdatedState(onResize)
    Box(
        Modifier
            .fillMaxWidth()
            .height(22.dp)
            .pointerInput(atBottom) {
                detectVerticalDragGestures { change, dragAmount ->
                    change.consume()
                    // Dragging the panel's free edge outward makes it taller: down for a top panel,
                    // up for a bottom panel.
                    val grow = if (atBottom) -dragAmount else dragAmount
                    resizeCallback.value(with(density) { grow.toDp().value })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(44.dp)
                .height(4.dp)
                .clip(CircleShape)
                .border(0.5.dp, cs.outline.copy(alpha = 0.4f), CircleShape)
                .background(cs.onSurfaceVariant.copy(alpha = 0.38f)),
        )
    }
}

/** A compact removable chip showing the video or PDF the AI is answering about. */
@Composable
private fun ContextChip(
    label: String,
    icon: String,
    iconFallback: String,
    title: String,
    clearDescription: String,
    onClear: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = cs.primaryContainer.copy(alpha = 0.45f),
    ) {
        Row(
            Modifier.padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(icon, size = 18.dp, tint = cs.primary, fallback = iconFallback)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.primary,
                    maxLines = 1,
                )
                Text(
                    title,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                Modifier.size(30.dp).clip(CircleShape).clickable(onClick = onClear),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    "close",
                    size = 14.dp,
                    tint = cs.onSurfaceVariant,
                    fallback = "\u2715",
                    contentDescription = clearDescription,
                )
            }
        }
    }
}
