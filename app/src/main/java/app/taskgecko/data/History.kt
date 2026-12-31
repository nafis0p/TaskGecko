package app.taskgecko.data

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
data class HistoryEntry(val url: String, val title: String, val time: Long)

/** One line of a saved chat. kind is the name of agent.Kind. */
@Serializable
data class ChatEntry(
    val kind: String,
    val text: String,
    /** Full entry details, such as the complete arguments of a tool call. */
    val detail: String? = null,
    /** The provider/model route that produced this entry. */
    val route: String? = null,
    /** Routes tried and failed before [route]. */
    val attempts: List<String> = emptyList(),
    /** When the entry was recorded (0 for chats saved before this was kept). */
    val time: Long = 0L,
)

@Serializable
data class Chat(
    val id: String,
    val title: String,
    val created: Long,
    val updated: Long,
    val entries: List<ChatEntry>,
    /** Project folder this chat belongs to, or null for an unfiled chat. */
    val projectId: String? = null,
)

/** A list kept in a JSON file in the app's private storage, saved in the background. */
private class JsonFileList<T>(
    private val file: File,
    private val ser: KSerializer<List<T>>,
    private val delayMs: Long = 800L,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    fun load(): List<T> =
        runCatching { json.decodeFromString(ser, file.readText()) }.getOrDefault(emptyList())

    fun save(items: List<T>) {
        job?.cancel()
        job = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            runCatching { synchronized(file) { file.writeText(json.encodeToString(ser, items)) } }
        }
    }

    /** Writes the list right away (used when the app goes to the background). */
    fun saveNow(items: List<T>) {
        job?.cancel()
        job = null
        runCatching { synchronized(file) { file.writeText(json.encodeToString(ser, items)) } }
    }
}

/** Browsing history, newest first. */
class HistoryStore(context: Context) {
    private val file = JsonFileList(
        File(context.filesDir, "history.json"),
        ListSerializer(HistoryEntry.serializer()),
        delayMs = 0L,
    )

    val entries = mutableStateListOf<HistoryEntry>().apply { addAll(file.load().map { it.sanitized() }) }

    fun record(url: String, title: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        val now = System.currentTimeMillis()
        val first = entries.firstOrNull()
        if (first != null && first.url == url && now - first.time < 60_000) {
            val t = title.ifBlank { first.title }
            // Refresh the title and, for a revisit after the page-load burst, the time as well.
            if (t != first.title || now - first.time > 3000) {
                entries[0] = first.copy(title = t, time = now)
                file.save(entries.toList())
            }
            return
        }
        entries.add(0, HistoryEntry(url, title.ifBlank { url }, now))
        while (entries.size > MAX) entries.removeAt(entries.size - 1)
        file.save(entries.toList())
    }

    /** Writes the history immediately so a visit is not lost if Android stops the app. */
    fun flush() {
        file.saveNow(entries.toList())
    }

    fun remove(entry: HistoryEntry) {
        entries.remove(entry)
        file.save(entries.toList())
    }

    fun clear() {
        entries.clear()
        file.save(emptyList())
    }

    private companion object {
        const val MAX = 3000
    }
}

/** Saved AI chats, most recently used first. */
class ChatStore(context: Context) {
    private val file = JsonFileList(
        File(context.filesDir, "chats.json"),
        ListSerializer(Chat.serializer()),
    )

    val chats = mutableStateListOf<Chat>().apply {
        val seen = HashSet<String>()
        for (raw in file.load()) {
            val clean = raw.sanitized()
            val id = clean.id.ifBlank { UUID.randomUUID().toString() }
            if (seen.add(id)) add(clean.copy(id = id))
        }
    }

    fun upsert(chat: Chat) {
        val clean = chat.sanitized()
        val i = chats.indexOfFirst { it.id == clean.id }
        if (i >= 0) chats.removeAt(i)
        chats.add(0, clean)
        while (chats.size > MAX) chats.removeAt(chats.size - 1)
        file.save(chats.toList())
    }

    fun delete(id: String) {
        chats.removeAll { it.id == id }
        file.save(chats.toList())
    }

    /** Unfiles chats when their project folder is removed (the chats themselves are kept). */
    fun clearProject(projectId: String) {
        var changed = false
        for (i in chats.indices) {
            val c = chats[i]
            if (c.projectId == projectId) {
                chats[i] = c.copy(projectId = null)
                changed = true
            }
        }
        if (changed) file.save(chats.toList())
    }

    fun clearAllProjects() {
        var changed = false
        for (i in chats.indices) {
            val c = chats[i]
            if (c.projectId != null) {
                chats[i] = c.copy(projectId = null)
                changed = true
            }
        }
        if (changed) file.save(chats.toList())
    }

    fun clear() {
        chats.clear()
        file.save(emptyList())
    }

    /**
     * Adds imported chats to the saved history. Existing chats are never overwritten: an imported
     * chat that reuses an id gets a new one. Returns how many imported chats were kept (the list
     * keeps at most [MAX] most recently updated chats).
     */
    fun importAll(items: List<Chat>): Int {
        if (items.isEmpty()) return 0
        val existingIds = chats.mapTo(HashSet()) { it.id }
        val usedIds = HashSet(existingIds)
        val incoming = ArrayList<Chat>(items.size)
        for (c in items) {
            var id = c.id.trim().ifBlank { UUID.randomUUID().toString() }
            if (!usedIds.add(id)) {
                do {
                    id = UUID.randomUUID().toString()
                } while (!usedIds.add(id))
            }
            incoming.add(c.copy(id = id).sanitized())
        }
        val merged = (incoming + chats).sortedByDescending { it.updated }.take(MAX)
        chats.clear()
        chats.addAll(merged)
        file.save(chats.toList())
        return merged.count { it.id !in existingIds }
    }

    private companion object {
        const val MAX = 100
    }
}
