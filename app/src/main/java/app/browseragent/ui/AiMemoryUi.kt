package app.browseragent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.browseragent.agent.AgentViewModel
import app.browseragent.agent.Kind
import app.browseragent.data.Chat
import app.browseragent.data.ChatProject
import app.browseragent.data.MemoryItem
import java.text.DateFormat
import java.util.Date

@Composable
internal fun AiSheetHeader(
    title: String,
    onBack: () -> Unit,
    action: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 2.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack) {
            AppIcon("arrow-back", size = 18.dp, fallback = "\u2190")
            Spacer(Modifier.width(4.dp))
            Text("Back")
        }
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        action()
    }
}

// ==================================================================== AI chat history

@Composable
internal fun AiChatHistorySheet(
    vm: AgentViewModel,
    transfer: ChatTransferState,
    onBack: () -> Unit,
    onOpened: () -> Unit,
) {
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var filing by remember { mutableStateOf<Chat?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
        AiSheetHeader("Chat history", onBack)
        Button(
            onClick = {
                vm.newChat()
                onOpened()
            },
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        ) {
            AppIcon("new_chat", size = 18.dp, fallback = "+")
            Spacer(Modifier.width(6.dp))
            Text("New chat")
        }
        ChatTransferButtons(transfer, vm.chats.chats.toList())
        if (transfer.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
        }
        Text(
            "Import accepts JSON chat exports. Private-tab chats are not saved or listed here.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (vm.chats.chats.isEmpty()) {
                item {
                    EmptyState(
                        icon = "chat_history",
                        title = "No saved chats yet",
                        message = "Normal-tab AI chats are saved here automatically. Private-tab chats are not saved.",
                    )
                }
            }
            items(vm.chats.chats, key = { it.id }) { c ->
                val projectName = c.projectId?.let { vm.memories.project(it)?.name }
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            vm.openChat(c)
                            onOpened()
                        }
                        .padding(start = 8.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            c.title.ifBlank { "(empty chat)" },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.Medium,
                        )
                        val n = c.entries.count { it.kind == Kind.USER.name }
                        Text(
                            (if (projectName != null) projectName + "  \u00b7  " else "") +
                                fmt.format(Date(c.updated)) + "  \u00b7  " + n + " message(s)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box {
                        TextButton(onClick = { menuFor = c.id }) {
                            AppIcon(
                                "more-vertical",
                                size = 18.dp,
                                fallback = "\u22ee",
                                contentDescription = "Chat options",
                            )
                        }
                        DropdownMenu(
                            expanded = menuFor == c.id,
                            onDismissRequest = { menuFor = null },
                        ) {
                            MenuRow("Export JSON", icon = "share", iconFallback = "\u2197") {
                                menuFor = null
                                transfer.exportJson(
                                    listOf(c),
                                    c.title.ifBlank { "browser-agent-chat" },
                                )
                            }
                            MenuRow("Export Markdown", icon = "share", iconFallback = "\u2197") {
                                menuFor = null
                                transfer.exportMarkdown(
                                    listOf(c),
                                    c.title.ifBlank { "browser-agent-chat" },
                                )
                            }
                            MenuRow("Move to project", icon = "project", iconFallback = "\ud83d\udcc1") {
                                menuFor = null
                                filing = c
                            }
                            MenuRow("Delete", icon = "delete_bin", iconFallback = "\ud83d\uddd1") {
                                menuFor = null
                                vm.deleteChat(c.id)
                            }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            }
        }
    }

    filing?.let { chat ->
        val projects = vm.memories.projects()
        AlertDialog(
            onDismissRequest = { filing = null },
            title = { Text("Move chat to project") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        chat.title.ifBlank { "(empty chat)" },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    ProjectPickRow(
                        title = "No project",
                        subtitle = "Keep this chat unfiled",
                        selected = chat.projectId == null,
                        onClick = {
                            vm.moveChatToProject(chat.id, null)
                            filing = null
                        },
                    )
                    for (p in projects) {
                        ProjectPickRow(
                            title = p.name,
                            subtitle = p.memory.size.toString() + " project memory item(s)",
                            selected = chat.projectId == p.id,
                            onClick = {
                                vm.moveChatToProject(chat.id, p.id)
                                filing = null
                            },
                        )
                    }
                    if (projects.isEmpty()) {
                        Text(
                            "No projects yet. Create one under Projects in the AI chat menu, then file chats here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { filing = null }) { Text("Close") } },
        )
    }
}

@Composable
private fun ProjectPickRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ==================================================================== projects

@Composable
internal fun AiProjectsSheet(vm: AgentViewModel, onBack: () -> Unit, onCloseSheet: () -> Unit) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    var showNew by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ChatProject?>(null) }
    var deleting by remember { mutableStateOf<ChatProject?>(null) }
    val projects = vm.memories.projects()
    val selected = selectedId?.let { id -> projects.firstOrNull { it.id == id } }
    LaunchedEffect(selectedId, projects) {
        if (selectedId != null && projects.none { it.id == selectedId }) selectedId = null
    }

    if (selected == null) {
        Column(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
            AiSheetHeader("Projects", onBack)
            Button(
                onClick = { showNew = true },
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            ) {
                AppIcon("project", size = 18.dp, fallback = "\ud83d\udcc1")
                Spacer(Modifier.width(6.dp))
                Text("New project")
            }
            Text(
                "Projects are folders for chats with their own instructions and project memory. " +
                    "Each chat belongs to one project or none.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
            if (projects.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    EmptyState(
                        icon = "project",
                        title = "No projects yet",
                        message = "Create a project to keep related chats and facts together.",
                    )
                }
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    items(projects, key = { it.id }) { p ->
                        ProjectCard(
                            project = p,
                            chatCount = vm.chats.chats.count { it.projectId == p.id },
                            current = vm.currentProjectId == p.id,
                            onClick = { selectedId = p.id },
                        )
                    }
                }
            }
        }
    } else {
        ProjectDetail(
            vm = vm,
            project = selected,
            onBack = { selectedId = null },
            onCloseSheet = onCloseSheet,
            onEdit = { editing = selected },
            onDelete = { deleting = selected },
        )
    }

    if (showNew) {
        ProjectEditorDialog(
            initial = null,
            onDismiss = { showNew = false },
            onSave = { name, instructions ->
                val created = vm.addProject(name, instructions)
                showNew = false
                if (created != null) selectedId = created.id
            },
        )
    }
    editing?.let { project ->
        ProjectEditorDialog(
            initial = project,
            onDismiss = { editing = null },
            onSave = { name, instructions ->
                vm.updateProject(project.id, name, instructions)
                editing = null
            },
        )
    }
    deleting?.let { project ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete project \"" + project.name + "\"?") },
            text = {
                Text(
                    "Its project memory and instructions are deleted. Its saved chats are kept, but become unfiled.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteProject(project.id)
                        deleting = null
                        selectedId = null
                    },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ProjectCard(
    project: ChatProject,
    chatCount: Int,
    current: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = cs.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon("project", size = 20.dp, tint = cs.primary, fallback = "\ud83d\udcc1")
                Spacer(Modifier.width(8.dp))
                Text(
                    project.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (current) {
                    Text(
                        "Current chat",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.primary,
                    )
                }
            }
            if (project.instructions.isNotBlank()) {
                Text(
                    project.instructions,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                project.memory.size.toString() + " memory item(s)  \u00b7  " + chatCount + " chat(s)",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ProjectDetail(
    vm: AgentViewModel,
    project: ChatProject,
    onBack: () -> Unit,
    onCloseSheet: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
        AiSheetHeader("Project", onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon("project", size = 24.dp, tint = cs.primary, fallback = "\ud83d\udcc1")
                Spacer(Modifier.width(8.dp))
                Text(
                    project.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                "Instructions for chats in this project",
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = cs.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    project.instructions.ifBlank {
                        "No project instructions yet. Edit the project to add how the AI should work here."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (project.instructions.isBlank()) cs.onSurfaceVariant else cs.onSurface,
                    modifier = Modifier.padding(10.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!vm.currentChatIsPrivate) {
                    Button(onClick = {
                        vm.newChatInProject(project.id)
                        onCloseSheet()
                    }) {
                        AppIcon("new_chat", size = 16.dp, fallback = "+")
                        Spacer(Modifier.width(5.dp))
                        Text("New chat here")
                    }
                    Spacer(Modifier.width(6.dp))
                    if (vm.currentProjectId != project.id) {
                        TextButton(onClick = {
                            vm.moveCurrentChatToProject(project.id)
                            onCloseSheet()
                        }) {
                            Text("File current chat here")
                        }
                    }
                }
                TextButton(onClick = onEdit) {
                    AppIcon("edit", size = 16.dp, fallback = "\u270e")
                    Spacer(Modifier.width(4.dp))
                    Text("Edit")
                }
                TextButton(onClick = onDelete) {
                    AppIcon("delete_bin", size = 16.dp, fallback = "\ud83d\uddd1")
                    Spacer(Modifier.width(4.dp))
                    Text("Delete")
                }
            }
            if (vm.currentChatIsPrivate) {
                Text(
                    "This is a private-tab chat. Private chats are never saved or filed in projects and " +
                        "never use project or global memory. Open a normal tab to use this project.",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.primary,
                )
            } else if (vm.currentProjectId == project.id) {
                Text(
                    "The current chat is filed in this project.",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.primary,
                )
            }
            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))
            MemoryEditor(
                vm = vm,
                projectId = project.id,
                title = "Project memory",
                subtitle = "Facts used only in this project's chats. Stored as separate items with stable ids.",
                emptyText = "No project memory yet. Add facts, preferences or decisions that should apply here.",
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ProjectEditorDialog(
    initial: ChatProject?,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var instructions by remember(initial?.id) { mutableStateOf(initial?.instructions.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New project" else "Edit project") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text("Project name") },
                    placeholder = { Text("e.g. Thesis, Work, Home buying") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = instructions,
                    onValueChange = { instructions = it },
                    label = { Text("Project instructions (optional)") },
                    placeholder = { Text("How the AI should help in this project") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Chats you start in this project use these instructions and this project's memory, " +
                        "plus global memory when it is turned on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank(),
                onClick = { onSave(name.trim(), instructions) },
            ) { Text(if (initial == null) "Create" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ==================================================================== memory

@Composable
internal fun AiMemorySheet(vm: AgentViewModel, onBack: () -> Unit) {
    val p = vm.prefs
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize()) {
        AiSheetHeader("Long-term memory", onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Memory facts are saved on this device only. They are stored as individual items with " +
                    "stable ids, not one running summary of the chat, so editing or resending an older " +
                    "message does not silently rewrite them.",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
            MemoryToggle(
                title = "Long-term memory",
                subtitle = "Master switch for global and project memory.",
                checked = p.longTermMemory,
                onChange = { p.chooseLongTermMemory(it) },
            )
            MemoryToggle(
                title = "Use global memory",
                subtitle = "Include global facts in normal-tab chats.",
                checked = p.useGlobalMemory,
                onChange = { p.chooseUseGlobalMemory(it) },
                enabled = p.longTermMemory,
            )
            MemoryToggle(
                title = "Use project memory",
                subtitle = "Include project instructions and project facts in that project's chats.",
                checked = p.useProjectMemory,
                onChange = { p.chooseUseProjectMemory(it) },
                enabled = p.longTermMemory,
            )
            MemoryToggle(
                title = "Let the AI update memory",
                subtitle = "The AI can only change memory when you ask it to, and asks you to confirm each change.",
                checked = p.memoryAiWrites,
                onChange = { p.chooseMemoryAiWrites(it) },
                enabled = p.longTermMemory,
            )
            Text(
                "Private-tab chats never read or change long-term memory. Never store passwords or " +
                    "card details here; keep those in the personal-data vault or Passwords.",
                style = MaterialTheme.typography.labelSmall,
                color = cs.primary,
            )
            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))

            if (!p.longTermMemory) {
                Text(
                    "Long-term memory is turned off. Existing items are kept, but they are not sent to the AI " +
                        "and the AI cannot add or change them until you turn it on.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
            MemoryEditor(
                vm = vm,
                projectId = null,
                title = "Global memory",
                subtitle = "Facts and preferences shared by normal-tab chats.",
                emptyText = "No global memory yet. Add a fact or preference you want the AI to remember.",
            )
            val project = vm.memories.project(vm.currentProjectId)
            if (project != null) {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))
                MemoryEditor(
                    vm = vm,
                    projectId = project.id,
                    title = "Project memory: " + project.name,
                    subtitle = "Facts used only in chats filed in this project.",
                    emptyText = "No project memory yet for this project.",
                )
            } else {
                Text(
                    "Open or start a chat in a project to see its project memory here. You can also edit " +
                        "it from Projects in the AI chat menu.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun MemoryToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) cs.onSurface else cs.onSurface.copy(alpha = 0.5f),
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun MemoryEditor(
    vm: AgentViewModel,
    projectId: String?,
    title: String,
    subtitle: String,
    emptyText: String,
) {
    val cs = MaterialTheme.colorScheme
    val stamp = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val items = if (projectId == null) {
        vm.memories.globalMemory()
    } else {
        vm.memories.project(projectId)?.memory.orEmpty()
    }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<MemoryItem?>(null) }
    var deleting by remember { mutableStateOf<MemoryItem?>(null) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    title + " (" + items.size + ")",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }
            TextButton(onClick = { adding = true }) {
                AppIcon("new_tab", size = 16.dp, fallback = "+")
                Spacer(Modifier.width(3.dp))
                Text("Add")
            }
        }
        if (items.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = cs.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    emptyText,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(10.dp),
                )
            }
        } else {
            for (item in items) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = cs.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 2.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "ID " + item.id.take(8) + "\u2026",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.primary,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(item.text, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(3.dp))
                            Text(
                                (if (item.sourceChatId.isNotBlank()) {
                                    "Saved by AI from chat " + item.sourceChatId.take(8) + "\u2026"
                                } else {
                                    "Added by you"
                                }) + "  \u00b7  " + stamp.format(Date(item.updated)),
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { editing = item }, modifier = Modifier.size(34.dp)) {
                            AppIcon(
                                "edit",
                                size = 16.dp,
                                tint = cs.onSurfaceVariant,
                                fallback = "\u270e",
                                contentDescription = "Edit memory",
                            )
                        }
                        IconButton(onClick = { deleting = item }, modifier = Modifier.size(34.dp)) {
                            AppIcon(
                                "delete_bin",
                                size = 16.dp,
                                tint = cs.onSurfaceVariant,
                                fallback = "\ud83d\uddd1",
                                contentDescription = "Delete memory",
                            )
                        }
                    }
                }
            }
        }
    }

    if (adding) {
        MemoryItemDialog(
            title = if (projectId == null) "Add global memory" else "Add project memory",
            initial = "",
            onDismiss = { adding = false },
            onSave = { text ->
                vm.addMemory(projectId, text)
                adding = false
            },
        )
    }
    editing?.let { item ->
        MemoryItemDialog(
            title = "Edit memory",
            initial = item.text,
            onDismiss = { editing = null },
            onSave = { text ->
                vm.updateMemory(projectId, item.id, text)
                editing = null
            },
        )
    }
    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this memory item?") },
            text = { Text(item.text) },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteMemory(projectId, item.id)
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun MemoryItemDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Fact or preference") },
                    placeholder = { Text("e.g. Prefer short answers with British spelling") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Keep secrets such as passwords or card numbers out of memory.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank(),
                onClick = { onSave(text.trim()) },
            ) { Text(if (initial.isBlank()) "Add" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
