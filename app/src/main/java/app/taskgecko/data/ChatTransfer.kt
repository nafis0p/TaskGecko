package app.taskgecko.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A chat file that cannot be exported or imported. The message is shown to the user. */
class ChatTransferException(message: String) : Exception(message)

/** The JSON format used to move AI chats between devices. */
@Serializable
data class ChatExport(
    val app: String = "taskgecko-chats",
    val format: Int = 1,
    val exportedAt: Long = System.currentTimeMillis(),
    val chats: List<Chat> = emptyList(),
)

/** Reads and writes AI chats as JSON (lossless, imported back) or Markdown (readable). */
object ChatTransfer {
    const val MAX_IMPORT_BYTES = 5 * 1024 * 1024
    private const val APP_ID = "taskgecko-chats"
    private const val LEGACY_APP_ID = "browser-agent-chats"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val pretty = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
    private val prettyAny = Json { prettyPrint = true }

    fun toJson(chat: Chat): String =
        pretty.encodeToString(ChatExport.serializer(), ChatExport(chats = listOf(chat)))

    fun toJsonAll(chats: List<Chat>): String =
        pretty.encodeToString(ChatExport.serializer(), ChatExport(chats = chats))

    /**
     * Accepts a TaskGecko chat export file (one or many chats), a bare list of chats, or a
     * single chat object. Entries with unknown kinds are ignored; a file with no usable chats is
     * rejected with a message that explains the problem.
     */
    fun parseImport(text: String): List<Chat> {
        val cleaned = text.trim().removePrefix("\uFEFF")
        if (cleaned.isEmpty()) throw ChatTransferException("The file is empty.")
        val root = try {
            Json.parseToJsonElement(cleaned)
        } catch (e: Exception) {
            throw ChatTransferException("This is not a TaskGecko chat export file.")
        }
        val chats = when (root) {
            is JsonObject -> {
                if (root.containsKey("chats")) {
                    val app = (root["app"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    if (app != null && app != APP_ID && app != LEGACY_APP_ID) {
                        throw ChatTransferException("This is not a TaskGecko chat export file.")
                    }
                    val format = (root["format"] as? JsonPrimitive)?.intOrNull ?: 1
                    if (format > 1) {
                        throw ChatTransferException(
                            "This chat file was made by a newer version of the app. Update the app first.",
                        )
                    }
                    val list = root["chats"] as? JsonArray
                        ?: throw ChatTransferException("This chat file has no chats in it.")
                    decodeChats(list.toString())
                } else {
                    listOf(decodeChat(root.toString()))
                }
            }
            is JsonArray -> decodeChats(cleaned)
            else -> throw ChatTransferException("This is not a TaskGecko chat export file.")
        }.filter { it.entries.isNotEmpty() }
        if (chats.isEmpty()) throw ChatTransferException("This chat file has no chats with messages in it.")
        return chats
    }

    private fun decodeChats(raw: String): List<Chat> = try {
        json.decodeFromString(ListSerializer(Chat.serializer()), raw)
    } catch (e: Exception) {
        throw ChatTransferException("This chat file is damaged or not in the right format.")
    }

    private fun decodeChat(raw: String): Chat = try {
        json.decodeFromString(Chat.serializer(), raw)
    } catch (e: Exception) {
        throw ChatTransferException("This chat file is damaged or not in the right format.")
    }

    /** A readable Markdown copy of a chat, with thoughts, tool calls and routes collapsible. */
    fun toMarkdown(chat: Chat): String = buildString {
        val title = chat.title.ifBlank { "AI chat" }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(chat.updated.takeIf { it > 0 } ?: System.currentTimeMillis()))
        appendLine("# $title")
        appendLine()
        appendLine("_Exported from TaskGecko · ${stamp}_")
        appendLine()
        for (entry in chat.entries) {
            when (entry.kind.uppercase()) {
                "USER" -> {
                    appendLine("## You")
                    appendLine()
                    appendLine(entry.text.trim())
                    appendLine()
                }
                "ASSISTANT" -> {
                    appendLine("## AI")
                    appendLine()
                    appendLine(entry.text.trim())
                    appendLine()
                    val routes = markdownRoutes(entry)
                    if (routes.isNotEmpty()) {
                        appendLine("<details>")
                        appendLine("<summary>Details (routes)</summary>")
                        appendLine()
                        appendLine(routes)
                        appendLine()
                        appendLine("</details>")
                        appendLine()
                    }
                }
                "REASONING" -> {
                    appendLine("<details>")
                    appendLine("<summary>Thoughts</summary>")
                    appendLine()
                    appendLine(entry.text.trim())
                    val routes = markdownRoutes(entry)
                    if (routes.isNotEmpty()) {
                        appendLine()
                        appendLine(routes)
                    }
                    appendLine()
                    appendLine("</details>")
                    appendLine()
                }
                "TOOL" -> {
                    val name = toolName(entry.text)
                    val args = entry.detail?.takeIf { it.isNotBlank() }
                        ?: entry.text.substringAfter('(', "").removeSuffix(")").takeIf { it.isNotBlank() }
                    appendLine("<details>")
                    appendLine("<summary>Tool call · $name</summary>")
                    if (args != null) {
                        appendLine()
                        val body = prettyJsonOrRaw(args)
                        val fence = if (body.contains("```")) "~~~~" else "```"
                        appendLine(fence)
                        appendLine(body)
                        appendLine(fence)
                    }
                    val routes = markdownRoutes(entry)
                    if (routes.isNotEmpty()) {
                        appendLine()
                        appendLine(routes)
                    }
                    appendLine()
                    appendLine("</details>")
                    appendLine()
                }
                "INFO" -> {
                    val routes = markdownRoutes(entry)
                    if (routes.isNotEmpty()) {
                        appendLine("<details>")
                        appendLine("<summary>Details (routes)</summary>")
                        appendLine()
                        appendLine(if (entry.text.startsWith("Fallback:", ignoreCase = true)) routes else entry.text)
                        appendLine()
                        appendLine("</details>")
                    } else {
                        appendLine("- " + entry.text)
                    }
                    appendLine()
                }
                "ERROR" -> {
                    appendLine("## Error")
                    appendLine()
                    appendLine(entry.text.trim())
                    appendLine()
                }
            }
        }
    }.trimEnd() + "\n"

    private fun toolName(text: String): String {
        val open = text.indexOf('(')
        return (if (open > 0) text.substring(0, open) else text).trim().ifBlank { "Tool" }
    }

    private fun markdownRoutes(e: ChatEntry): String {
        val route = e.route?.takeIf { it.isNotBlank() } ?: return ""
        return buildString {
            appendLine("- Used route: `" + route + "`")
            if (e.attempts.isNotEmpty()) {
                appendLine("- Tried before it:")
                for (a in e.attempts) appendLine("  - " + a)
            }
        }.trimEnd()
    }

    private fun prettyJsonOrRaw(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val el: JsonElement = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() ?: return trimmed
        return runCatching { prettyAny.encodeToString(JsonElement.serializer(), el) }.getOrDefault(trimmed)
    }
}
