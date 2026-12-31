package app.taskgecko.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** A site pinned on the start page. */
@Serializable
data class Shortcut(val title: String, val url: String)

/** template contains %s where the search text goes. */
data class SearchEngine(val key: String, val name: String, val template: String)

val SEARCH_ENGINES: List<SearchEngine> = listOf(
    SearchEngine("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q=%s"),
    SearchEngine("google", "Google", "https://www.google.com/search?q=%s"),
    SearchEngine("brave", "Brave Search", "https://search.brave.com/search?q=%s"),
    SearchEngine("bing", "Bing", "https://www.bing.com/search?q=%s"),
    SearchEngine("startpage", "Startpage", "https://www.startpage.com/do/search?q=%s"),
    SearchEngine("ecosia", "Ecosia", "https://www.ecosia.org/search?q=%s"),
)

/** argb is 0xAARRGGBB. */
data class Accent(val key: String, val name: String, val argb: Long)

val ACCENTS: List<Accent> = listOf(
    Accent("orange", "Orange", 0xFFFB542B),
    Accent("red", "Red", 0xFFE53935),
    Accent("pink", "Pink", 0xFFD81B60),
    Accent("violet", "Violet", 0xFF7C4DFF),
    Accent("indigo", "Indigo", 0xFF3949AB),
    Accent("blue", "Blue", 0xFF1A73E8),
    Accent("cyan", "Cyan", 0xFF0097A7),
    Accent("teal", "Teal", 0xFF00796B),
    Accent("green", "Green", 0xFF2E7D32),
    Accent("amber", "Amber", 0xFFFFA000),
    Accent("slate", "Slate", 0xFF546E7A),
)

/** Settings persisted in encrypted shared preferences (keys never stored in plain text). */
class Store(context: Context) : McpTokenStore {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val prefs = EncryptedSharedPreferences.create(
        context,
        "secure_store",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    private val providerSer = ListSerializer(Provider.serializer())
    private val aliasSer = ListSerializer(ModelAlias.serializer())
    private val mcpSer = ListSerializer(McpServer.serializer())
    private val vaultSer = MapSerializer(String.serializer(), String.serializer())
    private val shortcutSer = ListSerializer(Shortcut.serializer())

    /** Saved AI providers. A fresh install has none: the AI stays optional until one is added. */
    var providers: List<Provider>
        get() = (load("providers", providerSer) ?: emptyList()).map { it.sanitized() }
        set(value) = save("providers", providerSer, value.map { it.sanitized() })

    /** Saved model aliases (empty until the user adds a provider and a model). */
    var aliases: List<ModelAlias>
        get() = (load("aliases", aliasSer) ?: emptyList()).map { it.sanitized() }
        set(value) = save("aliases", aliasSer, value.map { it.sanitized() })

    var mcpServers: List<McpServer>
        get() = (load("mcp", mcpSer) ?: emptyList())
            .map { it.sanitized() }
            .filter { it.id.isNotBlank() }
            .distinctBy { it.id }
        set(value) = save("mcp", mcpSer, value.map { it.sanitized() })

    private fun mcpTokenKey(serverId: String) = "mcp_oauth_$serverId"

    override fun loadMcpToken(serverId: String): McpOAuthTokens? =
        load(mcpTokenKey(serverId), McpOAuthTokens.serializer())

    override fun saveMcpToken(serverId: String, tokens: McpOAuthTokens) {
        save(mcpTokenKey(serverId), McpOAuthTokens.serializer(), tokens)
    }

    override fun clearMcpToken(serverId: String) {
        runCatching { prefs.edit().remove(mcpTokenKey(serverId)).apply() }
            .onFailure { DebugLog.e("Store", "Could not clear an MCP token", it) }
    }

    /** Private values (email, password, phone, card...) the AI can only use through placeholders. */
    var vault: Map<String, String>
        get() = (load("vault", vaultSer) ?: emptyMap())
            .entries.take(200)
            .associate {
                sanitizeDisplayText(it.key, 200) to sanitizeDisplayText(it.value, 8_000)
            }
        set(value) = save("vault", vaultSer, value)

    /** Custom system prompt; null means: use the built-in default. */
    var systemPrompt: String?
        get() = readString("system_prompt", null)
        set(value) {
            writeString("system_prompt", value)
        }

    /** Model used for the current run only (team roles). Never saved. */
    var aliasOverride: String? = null

    var activeAlias: String?
        get() = aliasOverride?.let { sanitizeDisplayText(it, 200) }
            ?: readString("active", null)?.let { sanitizeDisplayText(it, 200) }
            ?: aliases.firstOrNull()?.name
        set(value) {
            writeString("active", value)
        }

    // ---------------------------------------------------------------- agent team

    /** single, or team (planner + executor + checker). */
    var teamMode: String
        get() = readString("team_mode", "single") ?: "single"
        set(value) {
            writeString("team_mode", value)
        }

    /** How many times the checker may send the executor back to fix problems. */
    var maxFixRounds: Int
        get() = runCatching { prefs.getInt("fix_rounds", 1) }.getOrElse { 1 }
        set(value) {
            runCatching { prefs.edit().putInt("fix_rounds", value).apply() }.onFailure { DebugLog.e("Store", "Could not save settings", it) }
        }

    /** Model alias per role; empty means: the active model. */
    var plannerAlias: String
        get() = readString("planner_alias", "") ?: ""
        set(value) {
            writeString("planner_alias", value)
        }

    var executorAlias: String
        get() = readString("executor_alias", "") ?: ""
        set(value) {
            writeString("executor_alias", value)
        }

    var checkerAlias: String
        get() = readString("checker_alias", "") ?: ""
        set(value) {
            writeString("checker_alias", value)
        }

    /** Role instructions; null means: the built-in default. */
    var plannerPrompt: String?
        get() = readString("planner_prompt", null)
        set(value) {
            writeString("planner_prompt", value)
        }

    var executorPrompt: String?
        get() = readString("executor_prompt", null)
        set(value) {
            writeString("executor_prompt", value)
        }

    var checkerPrompt: String?
        get() = readString("checker_prompt", null)
        set(value) {
            writeString("checker_prompt", value)
        }

    // ---------------------------------------------------------------- browser settings

    /** Empty means: show the built-in start page. */
    var homepage: String
        get() = readString("homepage", "") ?: ""
        set(value) {
            writeString("homepage", value)
        }

    /** Last search mode chosen for Ask AI on videos and PDFs: auto, text or vector. */
    var ragMode: String
        get() = readString("rag_mode", "auto") ?: "auto"
        set(value) {
            writeString("rag_mode", value)
        }

    /** A key of SEARCH_ENGINES, or "custom". */
    var searchEngine: String
        get() = readString("search_engine", "duckduckgo") ?: "duckduckgo"
        set(value) {
            writeString("search_engine", value)
        }

    var customSearchUrl: String
        get() = readString("custom_search", "") ?: ""
        set(value) {
            writeString("custom_search", value)
        }

    /** system, light or dark. */
    var themeMode: String
        get() = readString("theme", "system") ?: "system"
        set(value) {
            writeString("theme", value)
        }

    /** A key of ACCENTS. */
    var accent: String
        get() = readString("accent", "orange") ?: "orange"
        set(value) {
            writeString("accent", value)
        }

    var shortcuts: List<Shortcut>
        get() = load("shortcuts", shortcutSer) ?: defaultShortcuts()
        set(value) = save("shortcuts", shortcutSer, value)

    /** The search URL with %s for the query, from the chosen search engine. */
    fun searchTemplate(): String {
        if (searchEngine == "custom") {
            val c = customSearchUrl
            if (c.contains("%s")) return c
        }
        return SEARCH_ENGINES.firstOrNull { it.key == searchEngine }?.template ?: SEARCH_ENGINES[0].template
    }

    private fun readString(key: String, fallback: String?): String? =
        try {
            prefs.getString(key, fallback)
        } catch (e: Throwable) {
            DebugLog.e("Store", "Could not read encrypted setting " + key, e)
            fallback
        }

    private fun writeString(key: String, value: String?) {
        try {
            val editor = prefs.edit()
            if (value == null) editor.remove(key) else editor.putString(key, value)
            editor.apply()
        } catch (e: Throwable) {
            DebugLog.e("Store", "Could not save encrypted setting " + key, e)
        }
    }

    private fun <T> load(key: String, ser: KSerializer<T>): T? {
        val raw = readString(key, null) ?: return null
        return try {
            json.decodeFromString(ser, raw)
        } catch (e: Throwable) {
            DebugLog.e("Store", "Could not decode saved " + key, e)
            null
        }
    }

    private fun <T> save(key: String, ser: KSerializer<T>, value: T) {
        val encoded = try {
            json.encodeToString(ser, value)
        } catch (e: Throwable) {
            DebugLog.e("Store", "Could not encode " + key, e)
            return
        }
        writeString(key, encoded)
    }

    private fun defaultShortcuts() = listOf(
        Shortcut("Wikipedia", "https://www.wikipedia.org"),
        Shortcut("YouTube", "https://m.youtube.com"),
        Shortcut("GitHub", "https://github.com"),
        Shortcut("Reddit", "https://www.reddit.com"),
        Shortcut("Gmail", "https://mail.google.com"),
        Shortcut("Maps", "https://maps.google.com"),
    )
}
