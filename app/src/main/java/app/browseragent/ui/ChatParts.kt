package app.browseragent.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.browseragent.agent.Kind
import app.browseragent.agent.LogEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The building blocks of the AI chat: bubbles, the steps accordion, the empty state and the
// edit box. The panel itself is in AiPanel.kt.

internal fun chatText(entries: List<LogEntry>): String =
    entries
        .filter { it.kind == Kind.USER || it.kind == Kind.ASSISTANT || it.kind == Kind.ERROR }
        .joinToString("\n\n") { (if (it.kind == Kind.USER) "You: " else "AI: ") + it.text }

/**
 * Messages are shown as bubbles; runs of tool and info lines are folded into one steps accordion.
 * index is the position of the message in the full list of entries (needed for editing).
 */
internal sealed class ChatItem {
    class Msg(val index: Int, val e: LogEntry) : ChatItem()
    class Steps(val start: Int, val lines: List<LogEntry>) : ChatItem()
}

internal fun groupEntries(entries: List<LogEntry>): List<ChatItem> {
    val out = ArrayList<ChatItem>()
    var current: ArrayList<LogEntry>? = null
    var currentStart = 0
    for ((idx, e) in entries.withIndex()) {
        if (e.kind == Kind.TOOL || e.kind == Kind.INFO) {
            val list = current ?: ArrayList<LogEntry>().also {
                current = it
                currentStart = idx
            }
            list.add(e)
        } else {
            val done = current
            if (done != null) {
                out.add(ChatItem.Steps(currentStart, done))
                current = null
            }
            out.add(ChatItem.Msg(idx, e))
        }
    }
    val tail = current
    if (tail != null) out.add(ChatItem.Steps(currentStart, tail))
    return out
}

private val TOOL_LABELS = mapOf(
    "navigate" to "Open page",
    "snapshot" to "Read page",
    "click" to "Click",
    "fill" to "Fill field",
    "select_option" to "Select option",
    "press_enter" to "Press Enter",
    "scroll" to "Scroll",
    "go_back" to "Go back",
    "list_tabs" to "List tabs",
    "open_tab" to "Open tab",
    "switch_tab" to "Switch tab",
    "close_tab" to "Close tab",
    "video_info" to "Video info",
    "video_search" to "Search video",
    "video_skim" to "Skim video",
    "video_read" to "Read video",
    "pdf_info" to "PDF info",
    "pdf_search" to "Search PDF",
    "pdf_read" to "Read PDF",
    "wait" to "Wait",
    "confirm" to "Ask for approval",
)

private class ToolStep(
    val label: String,
    val detail: String,
    val icon: String,
    val fallback: String,
    val rawArgs: String,
)

private fun toolLabel(name: String): String =
    TOOL_LABELS[name] ?: name.replace('_', ' ').replace('.', ' ').trim()
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

private fun formatToolArgs(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    if (obj != null) {
        return obj.entries.joinToString(" \u00b7 ") { (k, v) ->
            val value = (when (v) {
                is JsonPrimitive -> v.content
                else -> v.toString()
            }).replace('\n', ' ').trim()
            val label = k.replace('_', ' ')
            if (value.isEmpty()) label else label + ": " + value.take(90)
        }
    }
    return trimmed.removeSurrounding("{", "}").replace("\"", "").replace(",", " \u00b7 ").take(110)
}

private fun parseToolStep(text: String): ToolStep {
    val open = text.indexOf('(')
    val name = if (open > 0) text.substring(0, open).trim() else text.trim()
    val rawArgs = if (open > 0) text.substring(open + 1).removeSuffix(")") else ""
    val icon = when {
        name == "navigate" || name == "open_tab" || name == "switch_tab" -> "globe" to "\ud83c\udf10"
        name == "snapshot" -> "search_in_page" to "\ud83d\udd0d"
        name == "click" || name == "press_enter" -> "arrow-forward" to "\u27a4"
        name == "fill" || name == "select_option" -> "edit" to "\u270e"
        name == "scroll" -> "chevron-down" to "\u25be"
        name == "go_back" -> "arrow-back" to "\u2190"
        name == "list_tabs" || name == "close_tab" -> "tabs" to "\u25a4"
        name.startsWith("video_") -> "video" to "\u25b6"
        name.startsWith("pdf_") -> "pdf" to "\u25a4"
        name == "wait" -> "pause" to "\u23f8"
        name == "confirm" -> "warning" to "\u26a0"
        else -> "sparkles" to "\u2726"
    }
    return ToolStep(toolLabel(name), formatToolArgs(rawArgs), icon.first, icon.second, rawArgs)
}

private val prettyJson = Json { prettyPrint = true }

private fun prettyJsonOrRaw(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val el: JsonElement = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() ?: return trimmed
    return runCatching { prettyJson.encodeToString(JsonElement.serializer(), el) }.getOrDefault(trimmed)
}

private fun formatTimestamp(time: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(time))

/** Collapsible list of what the agent did, with per-step status and readable tool details. */
@Composable
internal fun StepsGroup(
    lines: List<LogEntry>,
    expanded: Boolean,
    active: Boolean = false,
    paused: Boolean = false,
    onToggle: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val toolLines = lines.filter { it.kind == Kind.TOOL }
    val actions = toolLines.size
    val latest = toolLines.lastOrNull()?.let { parseToolStep(it.text) }
    val summary = latest?.let { step ->
        if (step.detail.isBlank()) step.label else step.label + " \u00b7 " + step.detail
    } ?: lines.lastOrNull()?.text?.take(60).orEmpty()
    val lastToolIndex = lines.indexOfLast { it.kind == Kind.TOOL }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (active) cs.primaryContainer.copy(alpha = 0.25f)
            else cs.surfaceContainerHigh.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, (if (active) cs.primary else cs.outlineVariant).copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = if (expanded) "Hide details" else "Show details", onClick = onToggle)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(shape = CircleShape, color = cs.primary.copy(alpha = 0.13f)) {
                    if (active && paused) {
                        AppIcon(
                            "pause",
                            size = 15.dp,
                            tint = cs.primary,
                            fallback = "\u23f8",
                            modifier = Modifier.padding(4.dp),
                        )
                    } else if (active) {
                        CircularProgressIndicator(
                            modifier = Modifier.padding(5.dp).size(15.dp),
                            strokeWidth = 2.dp,
                            color = cs.primary,
                        )
                    } else {
                        AppIcon(
                            "sparkles",
                            size = 15.dp,
                            tint = cs.primary,
                            fallback = "\u2726",
                            modifier = Modifier.padding(4.dp),
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (actions == 0) "Details"
                            else actions.toString() + (if (actions == 1) " step" else " steps"),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (active) {
                            Spacer(Modifier.width(6.dp))
                            Surface(shape = RoundedCornerShape(50), color = cs.primary.copy(alpha = 0.14f)) {
                                Text(
                                    if (paused) "Paused" else "Working",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.primary,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    if (!expanded && summary.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            summary,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                AppIcon(
                    if (expanded) "chevron-up" else "chevron-down",
                    size = 16.dp,
                    tint = cs.onSurfaceVariant,
                    fallback = if (expanded) "\u2303" else "\u2304",
                    contentDescription = if (expanded) "Hide details" else "Show details",
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.3f))
                    Spacer(Modifier.height(6.dp))
                    for ((index, l) in lines.withIndex()) {
                        if (l.kind == Kind.TOOL) {
                            ToolCallAccordion(l, active && index == lastToolIndex, paused)
                        } else {
                            InfoStepRow(l.text)
                        }
                    }
                }
            }
        }
    }
}

/** One tool call; tapping it opens the full arguments and route details. */
@Composable
private fun ToolCallAccordion(entry: LogEntry, active: Boolean, paused: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    val step = parseToolStep(entry.text)
    val rawArgs = entry.detail?.takeIf { it.isNotBlank() } ?: step.rawArgs
    val fullArgs = remember(entry.detail, entry.text) { prettyJsonOrRaw(rawArgs) }
    val key = entry.time.toString() + "|" + entry.text + "|" + (entry.detail ?: "")
    var open by remember(key) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val ctx = LocalContext.current

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClickLabel = if (open) "Hide tool details" else "Inspect tool details") { open = !open }
            .padding(vertical = 4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            Surface(
                shape = RoundedCornerShape(9.dp),
                color = if (active) cs.primary.copy(alpha = 0.16f) else cs.surfaceContainerHighest.copy(alpha = 0.8f),
            ) {
                Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
                    if (active && paused) {
                        AppIcon("pause", size = 14.dp, tint = cs.primary, fallback = "\u23f8")
                    } else if (active) {
                        CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp, color = cs.primary)
                    } else {
                        AppIcon(step.icon, size = 14.dp, tint = cs.primary, fallback = step.fallback)
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        step.label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    if (active) {
                        Text(
                            if (paused) "Paused" else "Running",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(4.dp))
                    } else {
                        AppIcon(
                            "check",
                            size = 13.dp,
                            tint = cs.primary.copy(alpha = 0.75f),
                            contentDescription = "Done",
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    AppIcon(
                        if (open) "chevron-up" else "chevron-down",
                        size = 14.dp,
                        tint = cs.onSurfaceVariant,
                        fallback = if (open) "\u2303" else "\u2304",
                        contentDescription = if (open) "Hide tool details" else "Inspect tool details",
                    )
                }
                if (step.detail.isNotBlank()) {
                    Spacer(Modifier.height(1.dp))
                    Text(
                        step.detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        maxLines = if (open) 4 else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = open,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = cs.surface.copy(alpha = 0.65f),
                border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth().padding(start = 34.dp, top = 6.dp),
            ) {
                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Tool details",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.primary,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (entry.time > 0) {
                            Text(
                                formatTimestamp(entry.time),
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                    if (fullArgs.isNotBlank()) {
                        SelectionContainer {
                            Text(
                                fullArgs,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = cs.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 240.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                        }
                        TextButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(fullArgs))
                                Toast.makeText(ctx, "Tool details copied", Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            AppIcon("copy", size = 14.dp, fallback = "\ud83d\udccb")
                            Spacer(Modifier.width(4.dp))
                            Text("Copy details", style = MaterialTheme.typography.labelSmall)
                        }
                    } else {
                        Text(
                            "No arguments were recorded for this call.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    RouteSummary(entry.route, entry.attempts)
                }
            }
        }
    }
}

@Composable
private fun RouteSummary(
    route: String?,
    attempts: List<String>,
    modifier: Modifier = Modifier,
) {
    if (route.isNullOrBlank() && attempts.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (!route.isNullOrBlank()) {
            Text(
                "Used route: " + route,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurface,
                fontWeight = FontWeight.Medium,
            )
        }
        if (attempts.isNotEmpty()) {
            Text(
                "Tried before:",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
            )
            for (a in attempts) {
                Text(
                    "\u2022 " + a,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

/** A collapsible "Details (routes)" block showing which route answered and what fell back. */
@Composable
internal fun RouteDetails(
    route: String?,
    attempts: List<String>,
    time: Long = 0L,
    modifier: Modifier = Modifier,
) {
    if (route.isNullOrBlank() && attempts.isEmpty() && time <= 0) return
    val cs = MaterialTheme.colorScheme
    val stateKey = (route ?: "") + "|" + attempts.joinToString("|") + "|" + time
    var open by remember(stateKey) { mutableStateOf(false) }
    val summary = when {
        !route.isNullOrBlank() -> route
        attempts.isNotEmpty() -> attempts.last()
        else -> "Recorded details"
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = cs.surfaceContainerHigh.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.35f)),
        modifier = modifier.fillMaxWidth(0.98f),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(
                        onClickLabel = if (open) "Hide details and routes" else "Show details and routes",
                    ) { open = !open }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppIcon(
                    "info",
                    size = 14.dp,
                    tint = cs.onSurfaceVariant,
                    fallback = "i",
                )
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Details (routes)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                    )
                    if (!open) {
                        Text(
                            summary,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                AppIcon(
                    if (open) "chevron-up" else "chevron-down",
                    size = 15.dp,
                    tint = cs.onSurfaceVariant,
                    fallback = if (open) "\u2303" else "\u2304",
                    contentDescription = if (open) "Hide details and routes" else "Show details and routes",
                )
            }
            AnimatedVisibility(
                visible = open,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(
                    Modifier.padding(start = 10.dp, end = 10.dp, bottom = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.3f))
                    if (route.isNullOrBlank()) {
                        Text(
                            "No route was recorded for this message.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    } else {
                        RouteSummary(route, attempts)
                    }
                    if (time > 0) {
                        Text(
                            "Recorded " + formatTimestamp(time),
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoStepRow(text: String) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.width(26.dp).padding(top = 6.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(5.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.55f)))
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun EmptyChat(modifier: Modifier, onPick: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ideas = listOf(
        Triple("Summarize this page", "Read the current page and give me a short summary.", "sparkles"),
        Triple("What can I do here?", "Look at this page and tell me which actions are possible here.", "search_in_page"),
        Triple("Fill the form on this page", "Find the form and fill it with my personal data.", "edit"),
    )
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(shape = CircleShape, color = cs.primaryContainer.copy(alpha = 0.65f)) {
            AppIcon(
                "sparkles",
                size = 24.dp,
                tint = cs.primary,
                fallback = "\u2726",
                modifier = Modifier.padding(12.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text("How can I help?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(2.dp))
        Text(
            "Ask about this page, or let the AI work for you.",
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
        )
        Spacer(Modifier.height(14.dp))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, prompt, icon) in ideas) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cs.surfaceContainerHigh.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth().clickable { onPick(prompt) },
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(34.dp).clip(RoundedCornerShape(12.dp))
                                .background(cs.primary.copy(alpha = 0.13f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            AppIcon(icon, size = 18.dp, tint = cs.primary, fallback = "\u2726")
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(1.dp))
                            Text(
                                prompt,
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier.size(26.dp).clip(CircleShape)
                                .background(cs.primary.copy(alpha = 0.10f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            AppIcon("chevron-right", size = 15.dp, tint = cs.primary, fallback = "\u203a")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantBubble(text: String) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.padding(start = 2.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(shape = CircleShape, color = cs.primary.copy(alpha = 0.13f)) {
            AppIcon(
                "sparkles",
                size = 12.dp,
                tint = cs.primary,
                fallback = "\u2726",
                modifier = Modifier.padding(4.dp),
            )
        }
        Spacer(Modifier.width(6.dp))
        Text(
            "AI",
            style = MaterialTheme.typography.labelSmall,
            color = cs.primary,
            fontWeight = FontWeight.SemiBold,
        )
    }
    Surface(
        shape = RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp),
        color = cs.surfaceContainerHigh.copy(alpha = 0.9f),
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(0.98f),
    ) {
        SelectionContainer {
            MarkdownText(
                text,
                cs.onSurface,
                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}

/** Reasoning from a thinking model. It stays separate from the answer, hidden until opened. */
@Composable
internal fun DeepThinkCard(
    text: String,
    live: Boolean = false,
    paused: Boolean = false,
    route: String? = null,
    attempts: List<String> = emptyList(),
    time: Long = 0L,
) {
    val cs = MaterialTheme.colorScheme
    // Keep the user's choice while streamed chunks arrive (live ignores the growing text), but
    // start hidden again when a different saved reasoning card reuses this spot.
    val stateKey = if (live) "" else text
    var open by remember(live, stateKey) { mutableStateOf(false) }
    val wordCount = remember(text, live) {
        if (live) 0
        else text.trim().split(Regex("\\s+")).count { it.isNotBlank() }
    }
    val preview = remember(text, live) {
        if (live) ""
        else text.trim().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(120)
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cs.primaryContainer.copy(alpha = 0.20f),
        border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.28f)),
        modifier = Modifier.fillMaxWidth(0.98f),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(
                        onClickLabel = if (open) "Hide reasoning" else "Show reasoning",
                    ) { open = !open }
                    .padding(start = 12.dp, end = 12.dp, top = 9.dp, bottom = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(shape = RoundedCornerShape(8.dp), color = cs.primary.copy(alpha = 0.14f)) {
                    AppIcon(
                        "deepthink",
                        size = 15.dp,
                        tint = cs.primary,
                        fallback = "\u25c7",
                        modifier = Modifier.padding(4.dp),
                    )
                }
                Spacer(Modifier.width(7.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Thoughts",
                            style = MaterialTheme.typography.labelLarge,
                            color = cs.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "DeepThink",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                        )
                        if (live) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (paused) "Paused" else "Reasoning\u2026",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (paused) cs.onSurfaceVariant else cs.primary,
                            )
                        } else if (wordCount > 0) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "$wordCount words",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                    if (!open && !live && preview.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            preview,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (live) {
                    if (!paused) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = cs.primary,
                        )
                    } else {
                        AppIcon(
                            "pause",
                            size = 14.dp,
                            tint = cs.onSurfaceVariant,
                            fallback = "\u23f8",
                            contentDescription = "Paused",
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                }
                AppIcon(
                    if (open) "chevron-up" else "chevron-down",
                    size = 16.dp,
                    tint = cs.onSurfaceVariant,
                    fallback = if (open) "\u2303" else "\u2304",
                    contentDescription = if (open) "Hide reasoning" else "Show reasoning",
                )
            }
            AnimatedVisibility(
                visible = open,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = cs.surface.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        SelectionContainer {
                            Text(
                                text.ifBlank { if (live) "Waiting for the model's reasoning\u2026" else "" },
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 260.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                        if (!live && (!route.isNullOrBlank() || attempts.isNotEmpty())) {
                            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.3f))
                            RouteSummary(
                                route,
                                attempts,
                                Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeepThinkWaiting(paused: Boolean) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cs.primaryContainer.copy(alpha = 0.20f),
        border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.28f)),
        modifier = Modifier.fillMaxWidth(0.98f),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = RoundedCornerShape(8.dp), color = cs.primary.copy(alpha = 0.14f)) {
                AppIcon(
                    "deepthink",
                    size = 15.dp,
                    tint = cs.primary,
                    fallback = "\u25c7",
                    modifier = Modifier.padding(4.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "DeepThink",
                    style = MaterialTheme.typography.labelLarge,
                    color = cs.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (paused) "Paused" else "Reasoning before answering\u2026",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }
            if (paused) {
                AppIcon(
                    "pause",
                    size = 15.dp,
                    tint = cs.onSurfaceVariant,
                    fallback = "\u23f8",
                    contentDescription = "Paused",
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = cs.primary,
                )
            }
        }
    }
}

/** The assistant bubble shown while chunks are still arriving. */
@Composable
internal fun StreamingReply(
    reasoning: String,
    text: String,
    paused: Boolean = false,
    deepThink: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (reasoning.isNotBlank()) {
            DeepThinkCard(reasoning, live = true, paused = paused)
        } else if (deepThink && text.isBlank()) {
            DeepThinkWaiting(paused)
        }
        if (text.isNotBlank()) {
            AssistantBubble(text)
        } else if (reasoning.isBlank() && !deepThink) {
            Row(
                Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (paused) {
                    AppIcon(
                        "pause",
                        size = 14.dp,
                        tint = cs.primary,
                        fallback = "\u23f8",
                        contentDescription = "Paused",
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = cs.primary,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    if (paused) "Paused" else "Thinking\u2026",
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                )
            }
        }
    }
}

/** The text box shown in place of a message while it is edited. */
@Composable
internal fun EditBox(
    text: String,
    onText: (String) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    saveLabel: String,
) {
    Column(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = text,
            onValueChange = onText,
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 10,
            shape = RoundedCornerShape(14.dp),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onCancel) {
                AppIcon("close", size = 16.dp, fallback = "\u2715")
                Spacer(Modifier.width(4.dp))
                Text("Cancel")
            }
            Button(onClick = onSave) {
                AppIcon("save", size = 16.dp, fallback = "\ud83d\udcbe")
                Spacer(Modifier.width(4.dp))
                Text(saveLabel)
            }
        }
    }
}

@Composable
private fun SmallAction(
    icon: String,
    fallback: String,
    label: String,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 8.dp),
    ) {
        AppIcon(icon, size = 15.dp, fallback = fallback)
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
internal fun Bubble(
    e: LogEntry,
    busy: Boolean,
    editing: Boolean,
    editText: String,
    onEditText: (String) -> Unit,
    onStartEdit: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onCopy: (String) -> Unit,
    onInspect: (LogEntry) -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    when (e.kind) {
        Kind.USER -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            if (editing) {
                EditBox(editText, onEditText, onCancel, onSave, "Save & resend")
            } else {
                Text(
                    "You",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(end = 6.dp, bottom = 3.dp),
                )
                Surface(
                    shape = RoundedCornerShape(topStart = 18.dp, topEnd = 6.dp, bottomStart = 18.dp, bottomEnd = 18.dp),
                    color = cs.primaryContainer,
                    modifier = Modifier.fillMaxWidth(0.86f),
                ) {
                    SelectionContainer {
                        Text(
                            e.text,
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            color = cs.onPrimaryContainer,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.End) {
                    SmallAction("copy", "\ud83d\udccb", "Copy") { onCopy(e.text) }
                    if (!busy) {
                        SmallAction("edit", "\u270e", "Edit", onStartEdit)
                    }
                    SmallAction("info", "i", "Inspect") { onInspect(e) }
                }
            }
        }
        Kind.ASSISTANT -> Column(Modifier.fillMaxWidth()) {
            if (editing) {
                EditBox(editText, onEditText, onCancel, onSave, "Save")
            } else {
                AssistantBubble(e.text)
                Row {
                    SmallAction("copy", "\ud83d\udccb", "Copy") { onCopy(e.text) }
                    if (!busy) {
                        SmallAction("edit", "\u270e", "Edit", onStartEdit)
                    }
                    SmallAction("info", "i", "Inspect") { onInspect(e) }
                }
                Spacer(Modifier.height(2.dp))
                RouteDetails(e.route, e.attempts, e.time)
            }
        }
        Kind.REASONING -> Column(Modifier.fillMaxWidth()) {
            DeepThinkCard(e.text, route = e.route, attempts = e.attempts, time = e.time)
            Row {
                SmallAction("copy", "\ud83d\udccb", "Copy") { onCopy(e.text) }
                SmallAction("info", "i", "Inspect") { onInspect(e) }
            }
        }
        Kind.ERROR -> Column(Modifier.fillMaxWidth()) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = cs.errorContainer,
                border = BorderStroke(1.dp, cs.error.copy(alpha = 0.3f)),
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    AppIcon("warning", size = 18.dp, tint = cs.onErrorContainer, fallback = "\u26a0")
                    Spacer(Modifier.width(8.dp))
                    SelectionContainer(Modifier.weight(1f)) {
                        Column {
                            Text(
                                "Something went wrong",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onErrorContainer,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(e.text, color = cs.onErrorContainer)
                        }
                    }
                }
            }
            Row {
                SmallAction("copy", "\ud83d\udccb", "Copy") { onCopy(e.text) }
                SmallAction("info", "i", "Inspect") { onInspect(e) }
            }
        }
        else -> {}
    }
}

/** Shows the complete text, metadata, route and tool details of one message. */
@Composable
internal fun InspectEntryDialog(
    entry: LogEntry,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val kindLabel = when (entry.kind) {
        Kind.USER -> "You"
        Kind.ASSISTANT -> "Assistant"
        Kind.REASONING -> "Thoughts"
        Kind.TOOL -> "Tool call"
        Kind.INFO -> "Details"
        Kind.ERROR -> "Error"
    }
    val fullText = remember(entry) {
        buildString {
            append("Type: ").append(kindLabel).append('\n')
            if (entry.time > 0) append("Time: ").append(formatTimestamp(entry.time)).append('\n')
            if (!entry.route.isNullOrBlank()) append("Route: ").append(entry.route).append('\n')
            if (entry.attempts.isNotEmpty()) {
                append("Tried before: ").append(entry.attempts.joinToString("; ")).append('\n')
            }
            append('\n').append(entry.text)
            entry.detail?.takeIf { it.isNotBlank() }?.let {
                append("\n\nFull details:\n").append(it)
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Inspect message") },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = cs.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            "Type: $kindLabel",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        if (entry.time > 0) {
                            Text(
                                "Time: " + formatTimestamp(entry.time),
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        if (!entry.route.isNullOrBlank()) {
                            Text(
                                "Route: " + entry.route,
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        if (entry.attempts.isNotEmpty()) {
                            Text(
                                "Tried before:",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                                fontWeight = FontWeight.Medium,
                            )
                            for (a in entry.attempts) {
                                Text(
                                    "\u2022 " + a,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Text(
                    if (entry.kind == Kind.TOOL) "Call" else "Text",
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                SelectionContainer {
                    Text(entry.text, style = MaterialTheme.typography.bodySmall)
                }
                entry.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                    Text(
                        if (entry.kind == Kind.TOOL) "Full arguments" else "Full details",
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    SelectionContainer {
                        Text(
                            detail,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onCopy(fullText) }) {
                AppIcon("copy", size = 15.dp, fallback = "\ud83d\udccb")
                Spacer(Modifier.width(4.dp))
                Text("Copy details")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
