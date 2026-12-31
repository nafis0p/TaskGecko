package app.taskgecko.data

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Optional in-app diagnostic log. It is off by default and does nothing until the user turns on
 * "Debug log" in Settings > About. Entries are kept in a small bounded buffer and in a private file
 * so the user can share a recent log from the same screen.
 *
 * Never pass passwords, API keys or page contents here. Page addresses are shortened to remove
 * queries and fragments before they are recorded.
 */
object DebugLog {
    private const val FILE_NAME = "debug-log.txt"
    private const val MAX_CHARS = 180_000
    private const val MAX_STACK_CHARS = 3_500

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private var chars = 0
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "debug-log").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var enabled = false

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    /** Called at app start with the saved setting. Does not clear a log from an earlier run. */
    fun configure(context: Context, on: Boolean) {
        init(context)
        synchronized(lock) {
            if (on && !enabled) {
                loadFileIntoBuffer()
                enabled = true
                recordLocked("I", "DebugLog", "App started")
            }
            enabled = on
        }
    }

    /** Called when the user turns the setting on or off. Turning on starts a fresh log. */
    fun setEnabled(context: Context, on: Boolean) {
        init(context)
        synchronized(lock) {
            if (on) {
                if (!enabled) {
                    lines.clear()
                    chars = 0
                    deleteFileAsync()
                    enabled = true
                    recordLocked("I", "DebugLog", "Debug logging enabled")
                }
            } else if (enabled) {
                recordLocked("I", "DebugLog", "Debug logging disabled")
                enabled = false
            }
        }
    }

    fun isEnabled(): Boolean = enabled

    fun i(tag: String, message: String) {
        Log.i(tag, message)
        record("I", tag, message, null)
    }

    fun w(tag: String, message: String, error: Throwable? = null) {
        Log.w(tag, message, error)
        record("W", tag, message, error)
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        Log.e(tag, message, error)
        record("E", tag, message, error)
    }

    private fun record(level: String, tag: String, message: String, error: Throwable?) {
        synchronized(lock) {
            if (!enabled) return
            recordLocked(level, tag, message, error)
        }
    }

    private fun formatLine(level: String, tag: String, message: String, error: Throwable?): String {
        val stamp = format.format(Date())
        val cleanMessage = message.replace('\n', ' ').take(4000)
        return buildString {
            append(stamp).append(' ').append(level).append('/').append(tag).append(": ").append(cleanMessage)
            if (error != null) {
                val trace = Log.getStackTraceString(error).trim().take(MAX_STACK_CHARS)
                if (trace.isNotEmpty()) append("\n").append(trace)
            }
        }
    }

    private fun recordLocked(level: String, tag: String, message: String, error: Throwable? = null) {
        val line = formatLine(level, tag, message, error)
        appendToMemory(line)
        appendToFileAsync(line + "\n")
    }

    /**
     * Records a fatal crash synchronously so the entry is on disk before the process ends. Only
     * writes when the user already turned debug logging on.
     */
    fun crash(tag: String, message: String, error: Throwable?) {
        val line = synchronized(lock) {
            if (!enabled) return
            val l = formatLine("E", tag, message, error)
            appendToMemory(l)
            l
        }
        val file = logFile() ?: return
        runCatching { file.appendText(line + "\n") }
    }

    private fun appendToMemory(line: String) {
        lines.addLast(line)
        chars += line.length + 1
        while (chars > MAX_CHARS && lines.size > 1) {
            val removed = lines.removeFirst()
            chars -= removed.length + 1
        }
    }

    private fun logFile(): File? {
        val ctx = appContext ?: return null
        return File(ctx.filesDir, FILE_NAME)
    }

    private fun loadFileIntoBuffer() {
        val file = logFile() ?: return
        if (!file.exists()) return
        runCatching {
            val text = file.readText().takeLast(MAX_CHARS)
            for (line in text.split('\n')) {
                if (line.isNotEmpty()) appendToMemory(line)
            }
        }
    }

    private fun appendToFileAsync(text: String) {
        val file = logFile() ?: return
        val snapshot = synchronized(lock) { if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n" }
        io.execute {
            runCatching {
                file.appendText(text)
                if (file.length() > MAX_CHARS) file.writeText(snapshot)
            }
        }
    }

    private fun deleteFileAsync() {
        val file = logFile() ?: return
        io.execute { runCatching { if (file.exists()) file.delete() } }
    }

    fun hasEntries(): Boolean = synchronized(lock) {
        lines.any { !it.endsWith("DebugLog: App started") && !it.endsWith("DebugLog: Debug logging enabled") }
    }

    /** Full shareable report: device/version header followed by the collected log lines. */
    fun exportText(context: Context): String {
        val body = synchronized(lock) { lines.joinToString("\n") }
        val version = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val name = info.versionName ?: "?"
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
            "$name (build $code)"
        }.getOrDefault("?")
        val model = (Build.MANUFACTURER.orEmpty() + " " + Build.MODEL.orEmpty()).trim().ifBlank { "Android device" }
        return buildString {
            appendLine("TaskGecko debug log")
            appendLine("App: $version")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device: $model")
            appendLine("Logging: " + if (enabled) "on" else "off")
            appendLine()
            append(sanitizeDisplayText(body.ifBlank { "(no log entries)" }, MAX_CHARS * 2))
            if (body.isNotBlank() && !body.endsWith("\n")) appendLine()
        }
    }

    /** A page address that is useful in a report without its query, fragment or credentials. */
    fun safeUrl(url: String?): String {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val noFragment = raw.substringBefore('#')
        val withoutQuery = noFragment.substringBefore('?')
        val schemeEnd = withoutQuery.indexOf("://")
        val cleaned = if (schemeEnd >= 0) {
            val scheme = withoutQuery.substring(0, schemeEnd)
            val rest = withoutQuery.substring(schemeEnd + 3).substringAfter('@')
            scheme + "://" + rest
        } else {
            withoutQuery
        }
        return cleaned.take(240)
    }
}
