package app.taskgecko.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * One long-term memory fact. Facts are stored as separate, editable entries with stable ids
 * instead of one growing summary of the chat. That matters because the user can edit or resend an
 * older message: a summary would quietly keep facts from a branch that was thrown away, while
 * these entries stay explicit, reviewable and individually removable.
 */
@Serializable
data class MemoryItem(
    val id: String,
    val text: String,
    val created: Long,
    val updated: Long,
    /** The chat this fact came from, when it was added by the AI. Empty for hand-written facts. */
    val sourceChatId: String = "",
)

/** A folder for chats with its own instructions and project-scoped long-term memory. */
@Serializable
data class ChatProject(
    val id: String,
    val name: String,
    val instructions: String = "",
    val created: Long,
    val updated: Long,
    val memory: List<MemoryItem> = emptyList(),
)

@Serializable
data class MemoryData(
    val global: List<MemoryItem> = emptyList(),
    val projects: List<ChatProject> = emptyList(),
)

/**
 * Projects and long-term memory, kept on the device only in a JSON file in app-private storage.
 * Private tabs never read or write this store (the agent checks that before using it).
 */
class MemoryStore(context: Context) {
    private val file = File(context.filesDir, "memory.json")
    private val tmpFile = File(context.filesDir, "memory.json.tmp")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // One writer thread keeps saves in order and off the main thread. Writes go to a temp file
    // first so a crash mid-save cannot truncate the existing memory list.
    private val scope = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor { r ->
            Thread(r, "taskgecko-memory").apply { isDaemon = true }
        }.asCoroutineDispatcher(),
    )

    /** Observable snapshot so Compose screens update at once after every edit. */
    var data by mutableStateOf(load())
        private set

    private fun load(): MemoryData {
        val raw = runCatching {
            json.decodeFromString(MemoryData.serializer(), file.readText())
        }.getOrDefault(MemoryData()).sanitized()
        val projectIds = HashSet<String>()
        val projects = raw.projects.mapNotNull { p ->
            val id = p.id.ifBlank { UUID.randomUUID().toString() }
            if (!projectIds.add(id)) return@mapNotNull null
            val seen = HashSet<String>()
            val memory = p.memory.mapNotNull { m ->
                val mid = m.id.ifBlank { UUID.randomUUID().toString() }
                if (seen.add(mid)) m.copy(id = mid) else null
            }
            p.copy(id = id, memory = memory)
        }
        val seenGlobal = HashSet<String>()
        val global = raw.global.mapNotNull { m ->
            val mid = m.id.ifBlank { UUID.randomUUID().toString() }
            if (seenGlobal.add(mid)) m.copy(id = mid) else null
        }
        return raw.copy(global = global, projects = projects)
    }

    private fun update(transform: (MemoryData) -> MemoryData) {
        val snapshot = transform(data)
        if (snapshot == data) return
        data = snapshot
        scope.launch {
            runCatching {
                val encoded = json.encodeToString(MemoryData.serializer(), snapshot)
                tmpFile.writeText(encoded)
                if (!tmpFile.renameTo(file)) {
                    file.writeText(encoded)
                    tmpFile.delete()
                }
            }
        }
    }

    fun globalMemory(): List<MemoryItem> = data.global

    fun projects(): List<ChatProject> = data.projects

    fun project(id: String?): ChatProject? =
        if (id == null) null else data.projects.firstOrNull { it.id == id }

    fun addProject(name: String, instructions: String): ChatProject? {
        val clean = name.trim()
        if (clean.isEmpty()) return null
        val now = System.currentTimeMillis()
        val project = ChatProject(
            id = UUID.randomUUID().toString(),
            name = clean.take(80),
            instructions = instructions.trim().take(4000),
            created = now,
            updated = now,
        )
        update { it.copy(projects = it.projects + project) }
        return project
    }

    fun updateProject(id: String, name: String, instructions: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        update { data ->
            data.copy(
                projects = data.projects.map { p ->
                    if (p.id == id) {
                        p.copy(name = clean.take(80), instructions = instructions.trim().take(4000), updated = now)
                    } else {
                        p
                    }
                },
            )
        }
    }

    fun deleteProject(id: String) {
        update { data -> data.copy(projects = data.projects.filterNot { it.id == id }) }
    }

    fun addMemory(projectId: String?, text: String, sourceChatId: String = ""): MemoryItem? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val now = System.currentTimeMillis()
        val item = MemoryItem(
            id = UUID.randomUUID().toString(),
            text = clean.take(2000),
            created = now,
            updated = now,
            sourceChatId = sourceChatId,
        )
        if (projectId == null) {
            update { it.copy(global = it.global + item) }
        } else {
            if (project(projectId) == null) return null
            update { data ->
                data.copy(
                    projects = data.projects.map { p ->
                        if (p.id == projectId) p.copy(memory = p.memory + item, updated = now) else p
                    },
                )
            }
        }
        return item
    }

    fun updateMemory(projectId: String?, id: String, text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        var changed = false
        val now = System.currentTimeMillis()
        update { data ->
            if (projectId == null) {
                if (data.global.none { it.id == id }) return@update data
                changed = true
                data.copy(
                    global = data.global.map { m ->
                        if (m.id == id) m.copy(text = clean.take(2000), updated = now) else m
                    },
                )
            } else {
                if (data.projects.none { p -> p.id == projectId && p.memory.any { it.id == id } }) {
                    return@update data
                }
                changed = true
                data.copy(
                    projects = data.projects.map { p ->
                        if (p.id != projectId) {
                            p
                        } else {
                            p.copy(
                                memory = p.memory.map { m ->
                                    if (m.id == id) m.copy(text = clean.take(2000), updated = now) else m
                                },
                                updated = now,
                            )
                        }
                    },
                )
            }
        }
        return changed
    }

    fun deleteMemory(projectId: String?, id: String): Boolean {
        var removed = false
        update { data ->
            if (projectId == null) {
                if (data.global.none { it.id == id }) return@update data
                removed = true
                data.copy(global = data.global.filterNot { it.id == id })
            } else {
                val project = data.projects.firstOrNull { it.id == projectId } ?: return@update data
                if (project.memory.none { it.id == id }) return@update data
                removed = true
                data.copy(
                    projects = data.projects.map { p ->
                        if (p.id == projectId) p.copy(memory = p.memory.filterNot { it.id == id }) else p
                    },
                )
            }
        }
        return removed
    }

    fun clearProject(projectId: String) {
        update { data ->
            data.copy(
                projects = data.projects.map { p ->
                    if (p.id == projectId) p.copy(memory = emptyList()) else p
                },
            )
        }
    }

    fun clearAll() {
        update { MemoryData() }
    }
}
