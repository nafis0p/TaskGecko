package app.taskgecko.agent

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.taskgecko.browser.BrowserController
import app.taskgecko.data.AppPrefs
import app.taskgecko.data.DebugLog
import app.taskgecko.data.Chat
import app.taskgecko.data.ChatEntry
import app.taskgecko.data.ChatProject
import app.taskgecko.data.ChatStore
import app.taskgecko.data.MemoryItem
import app.taskgecko.data.MemoryStore
import app.taskgecko.data.HistoryStore
import app.taskgecko.data.McpServer
import app.taskgecko.data.McpTokenStatus
import app.taskgecko.data.resolvedHeaders
import app.taskgecko.data.ModelAlias
import app.taskgecko.data.friendlyNetworkError
import app.taskgecko.data.Provider
import app.taskgecko.data.Shortcut
import app.taskgecko.data.Store
import app.taskgecko.llm.EmbeddingClient
import app.taskgecko.llm.LlmRouter
import app.taskgecko.llm.Thinking
import app.taskgecko.mcp.McpConnectionInfo
import app.taskgecko.mcp.McpHub
import app.taskgecko.mcp.McpOAuthService
import app.taskgecko.mcp.McpProbe
import app.taskgecko.mcp.McpProbeResult
import app.taskgecko.mcp.McpRegistry
import app.taskgecko.mcp.McpRegistryServer
import app.taskgecko.mcp.McpTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.UUID
import java.util.concurrent.TimeUnit

class AgentViewModel(app: Application) : AndroidViewModel(app), AgentUi {
    val store = Store(app)
    val history = HistoryStore(app)
    val chats = ChatStore(app)
    val memories = MemoryStore(app)

    /** Interface and privacy preferences (one shared instance for the whole app). */
    val prefs = AppPrefs(app)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()
    private val router = LlmRouter(store, http)
    private val embeddings = EmbeddingClient(store, http)

    /** MCP requests never follow redirects, so custom auth headers cannot leak to another host. */
    private val mcpHttp = http.newBuilder()
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val mcpRegistryHttp = http.newBuilder()
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val mcpOAuth = McpOAuthService(http, store)
    private val hub = McpHub(mcpHttp, mcpOAuth) { store.vault }

    private var browser: BrowserController? = null
    private var agent: Agent? = null
    private var orchestrator: Orchestrator? = null
    private var job: Job? = null
    private var pending: CompletableDeferred<Boolean>? = null

    // The last thing the executor said (the team's checker reads it).
    private var lastAssistant = ""

    // The chat that is currently open (saved automatically, unless it is a private-tab chat).
    private var chatId = UUID.randomUUID().toString()
    private var chatCreated = System.currentTimeMillis()
    private var pendingContext: String? = null
    private var chatPrivate = false

    /** True when the open chat belongs to a private tab: it is never saved, filed or given memory. */
    val currentChatIsPrivate: Boolean
        get() = chatPrivate

    /** Project folder of the current chat, or null for an unfiled chat. */
    var currentProjectId by mutableStateOf<String?>(null)
        private set

    // Identifies the current run/chat so a stopped run cannot add entries to a newly opened chat.
    private var runGen = 0

    val entries = mutableStateListOf<LogEntry>()

    var running by mutableStateOf(false)
        private set

    /** The reply that is currently arriving from the provider (not yet saved to entries). */
    var streaming by mutableStateOf(false)
        private set

    var streamingText by mutableStateOf("")
        private set

    var streamingReasoning by mutableStateOf("")
        private set

    private val mainHandler = Handler(Looper.getMainLooper())

    /** True while the agent is paused between two steps. */
    var paused by mutableStateOf(false)
        private set

    var pendingConfirm by mutableStateOf<String?>(null)
        private set

    /** Saved AI providers, observable so the AI screens update right after Save. */
    var providers by mutableStateOf(store.providers)
        private set

    var aliases by mutableStateOf(store.aliases)
        private set

    var activeAlias by mutableStateOf(store.activeAlias)
        private set

    /** Ask AI RAG mode chosen in the last PDF/video dialog: auto, text or vector. */
    var ragMode by mutableStateOf(RagModes.normalize(store.ragMode))
        private set

    /** Result of the last embedding model test in Providers & models. */
    var embeddingTestStatus by mutableStateOf("")
        private set

    var embeddingTesting by mutableStateOf(false)
        private set

    /** True when at least one route of the active model can think. */
    val deepThinkSupported: Boolean
        get() = Thinking.supportsAlias(providers, aliases, activeAlias)

    /** True when DeepThink is switched on and the active model supports it. */
    val deepThinkOn: Boolean
        get() = prefs.deepThink && deepThinkSupported

    /** True once a provider with a key and a matching model route have been saved. */
    val aiConfigured: Boolean
        get() {
            val usable = providers.filter {
                it.name.isNotBlank() && it.baseUrl.isNotBlank() && it.apiKey.isNotBlank()
            }
            if (usable.isEmpty() || aliases.isEmpty()) return false
            return aliases.any { a ->
                a.routes.any { r ->
                    usable.any { p -> p.name.equals(r.provider, ignoreCase = true) }
                }
            }
        }

    var mcpStatus by mutableStateOf("")
        private set

    /** Tools discovered by the last connection test, per server id. */
    var mcpTools by mutableStateOf<Map<String, List<McpTool>>>(emptyMap())
        private set

    /** Last connection error per server id (for example an OAuth sign-in or key problem). */
    var mcpErrors by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    /** Servers whose OAuth token is saved on this device. */
    var mcpSignedInIds by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Token expiry and refresh state per server, shown in connector diagnostics. */
    var mcpTokenStatus by mutableStateOf<Map<String, McpTokenStatus>>(emptyMap())
        private set

    /** Server ids with a health check currently running. */
    var mcpHealthChecking by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Server id while its OAuth sign-in tab is open. */
    var mcpOauthBusy by mutableStateOf<String?>(null)
        private set

    /** A short message about the last connector action or sign-in. */
    var mcpOauthMessage by mutableStateOf("")
        private set

    /** Changes when connectors or tokens change, so the MCP screen can refresh from the store. */
    var mcpRevision by mutableIntStateOf(0)
        private set

    private var mcpOauthJob: Job? = null

    init {
        refreshMcpAuthState()
    }

    private fun refreshMcpAuthState() {
        val status = LinkedHashMap<String, McpTokenStatus>()
        for (s in store.mcpServers) {
            val token = store.loadMcpToken(s.id) ?: continue
            if (token.accessToken.isBlank()) continue
            status[s.id] = McpTokenStatus(
                signedIn = true,
                expiresAt = token.expiresAt,
                canRefresh = token.refreshToken.isNotBlank(),
            )
        }
        mcpTokenStatus = status
        mcpSignedInIds = status.filterValues { it.signedIn }.keys
    }

    /** Searches the MCP Registry for remote Streamable HTTP connectors. */
    suspend fun searchMcpConnectors(query: String): List<McpRegistryServer> {
        DebugLog.i("MCP", "Searching registry (query length=" + query.trim().length + ")")
        return McpRegistry.search(mcpRegistryHttp, query)
    }

    /** Imports a server manifest from a registry URL not listed in the registry search. */
    suspend fun importMcpRegistryUrl(url: String): McpRegistryServer =
        McpRegistry.importFromUrl(mcpRegistryHttp, url)

    /** Checks a not-yet-saved connector and says whether it needs no key, OAuth or an API key. */
    suspend fun probeMcpCandidate(server: McpServer): McpProbeResult =
        McpProbe.probe(server, mcpHttp, mcpOAuth, store.vault)

    /** Saves edits, forgets tokens of removed servers and drops cached connections. */
    fun setMcpServers(list: List<McpServer>) {
        val before = store.mcpServers.map { it.id }.toSet()
        store.mcpServers = list
        val keep = list.map { it.id }.toSet()
        for (id in before - keep) {
            store.clearMcpToken(id)
            mcpErrors = mcpErrors - id
        }
        hub.clearAll()
        refreshMcpAuthState()
        mcpRevision++
    }

    /** Adds a connector after the dialog checked it; OAuth connectors are enabled after sign-in succeeds. */
    fun addMcpServer(server: McpServer, startSignIn: Boolean, onOpenUrl: (String) -> Unit) {
        val existing = store.mcpServers
        if (existing.any { it.id == server.id }) return
        val saved = server.copy(enabled = !startSignIn)
        store.mcpServers = existing + saved
        hub.clear(server.id)
        refreshMcpAuthState()
        mcpRevision++
        if (startSignIn) {
            signInMcp(saved.id, onOpenUrl)
        } else {
            mcpOauthMessage = "Added " + saved.name + "."
            testMcp()
        }
    }

    /** Starts (or retries) OAuth sign-in for a saved connector. */
    fun signInMcp(serverId: String, onOpenUrl: (String) -> Unit) {
        if (mcpOauthBusy != null) {
            mcpOauthMessage = "Another sign-in is already in progress. Cancel it first."
            return
        }
        val server = store.mcpServers.firstOrNull { it.id == serverId } ?: return
        mcpOauthBusy = serverId
        mcpOauthMessage = "Checking sign-in options..."
        mcpOauthJob = viewModelScope.launch {
            try {
                // Send a real MCP request first so the server can return its WWW-Authenticate
                // challenge (some OAuth servers only reveal their metadata URL there).
                val variables = store.vault
                val probe = withContext(Dispatchers.IO) {
                    McpProbe.probe(
                        server.copy(
                            headerName = "",
                            headerValue = "",
                            extraHeaders = server.extraHeaders.filterKeys {
                                !it.equals("Authorization", ignoreCase = true)
                            },
                        ),
                        mcpHttp,
                        mcpOAuth,
                        variables,
                    )
                }
                val discovery = probe.discovery ?: withContext(Dispatchers.IO) {
                    mcpOAuth.discover(
                        server.url,
                        "",
                        server.resolvedHeaders(variables)
                            .filterKeys { !it.equals("Authorization", ignoreCase = true) },
                    )
                }
                if (discovery == null) {
                    mcpOauthMessage = "This server did not advertise OAuth sign-in. Add an API key or header instead."
                    return@launch
                }
                if (discovery.registrationEndpoint.isBlank()) {
                    mcpOauthMessage = "This server uses OAuth, but its provider doesn't allow automatic app sign-in. " +
                        "Add an API key or token instead."
                    return@launch
                }
                if (!server.oauthAvailable) {
                    store.mcpServers = store.mcpServers.map {
                        if (it.id == serverId) it.copy(oauthAvailable = true) else it
                    }
                    mcpRevision++
                }
                mcpOauthMessage = "Waiting for sign-in in the browser tab..."
                mcpOAuth.authorize(server, discovery) { url ->
                    withContext(Dispatchers.Main.immediate) { onOpenUrl(url) }
                }
                store.mcpServers = store.mcpServers.map {
                    if (it.id == serverId) it.copy(enabled = true) else it
                }
                hub.clear(serverId)
                mcpErrors = mcpErrors - serverId
                refreshMcpAuthState()
                mcpRevision++
                mcpOauthMessage = "Signed in to " + server.name + "."
                testMcp()
            } catch (e: CancellationException) {
                mcpOauthMessage = "Sign-in cancelled."
            } catch (e: Throwable) {
                DebugLog.e("MCP", "OAuth sign-in failed", e)
                mcpOauthMessage = "Sign-in failed: " +
                    friendlyNetworkError(e, "Please try again.", "the sign-in service")
                refreshMcpAuthState()
                mcpRevision++
            } finally {
                mcpOauthBusy = null
                mcpOauthJob = null
            }
        }
    }

    fun cancelMcpOAuth() {
        mcpOauthJob?.cancel()
        mcpOauthMessage = "Sign-in cancelled."
    }

    /** Removes a connector's OAuth tokens and disables it until the user signs in again. */
    fun signOutMcp(serverId: String) {
        val server = store.mcpServers.firstOrNull { it.id == serverId } ?: return
        store.clearMcpToken(serverId)
        store.mcpServers = store.mcpServers.map {
            if (it.id == serverId) it.copy(enabled = false) else it
        }
        hub.clear(serverId)
        mcpErrors = mcpErrors - serverId
        refreshMcpAuthState()
        mcpRevision++
        mcpOauthMessage = "Signed out of " + server.name + ". Tap Sign in to reconnect."
    }

    // Appearance and browser settings (observable so the UI updates at once).
    // The functions that change them are named with the prefixes choose or save on purpose: a
    // function called setAccent would clash with the generated setter of the property.
    var themeMode by mutableStateOf(store.themeMode)
        private set

    var accent by mutableStateOf(store.accent)
        private set

    var searchEngine by mutableStateOf(store.searchEngine)
        private set

    var shortcuts by mutableStateOf(store.shortcuts)
        private set

    fun attach(b: BrowserController) {
        if (browser !== b) {
            browser = b
            b.searchTemplate = store.searchTemplate()
            b.onPageLoaded = { url, title -> history.record(url, title) }
            val a = Agent(
                router = router,
                embeddings = embeddings,
                browser = b,
                hub = hub,
                store = store,
                ui = this,
                prefs = prefs,
                memories = memories,
                projectId = { currentProjectId },
                chatId = { if (chatPrivate) "" else chatId },
                privateChat = { chatPrivate },
            )
            agent = a
            orchestrator = Orchestrator(
                router,
                b,
                store,
                this,
                { lastAssistant },
                { lastAssistant = "" },
                prefs,
                pauseGate = { a.awaitPauseGate() },
            )
        }
    }

    override fun log(
        kind: Kind,
        text: String,
        detail: String?,
        route: String?,
        attempts: List<String>,
    ) {
        if (kind == Kind.ASSISTANT) lastAssistant = text
        entries.add(LogEntry(kind, text, detail, route, attempts))
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post { block() }
    }

    override fun streamStart() = onMain {
        mainHandler.removeCallbacksAndMessages(null)
        streaming = true
        streamingText = ""
        streamingReasoning = ""
    }

    override fun streamDelta(kind: Kind, text: String) {
        if (text.isEmpty()) return
        onMain {
            if (!streaming) return@onMain
            if (kind == Kind.REASONING) {
                streamingReasoning += text
            } else {
                streamingText += text
            }
        }
    }

    override fun streamEnd() = onMain {
        mainHandler.removeCallbacksAndMessages(null)
        streaming = false
        streamingText = ""
        streamingReasoning = ""
    }

    override suspend fun confirm(message: String): Boolean {
        val d = CompletableDeferred<Boolean>()
        pending = d
        pendingConfirm = message
        val answer = d.await()
        pendingConfirm = null
        return answer
    }

    fun answerConfirm(ok: Boolean) {
        pending?.complete(ok)
    }

    // ---------------------------------------------------------------- chats

    private fun inPrivateTab(): Boolean = browser?.current?.isPrivate == true

    private fun persistChat() {
        if (chatPrivate) return
        val first = entries.firstOrNull { it.kind == Kind.USER } ?: return
        chats.upsert(
            Chat(
                id = chatId,
                title = first.text.trim().take(48),
                created = chatCreated,
                updated = System.currentTimeMillis(),
                entries = entries.takeLast(MAX_CHAT_ENTRIES).map { it.toChatEntry() },
                projectId = currentProjectId,
            ),
        )
    }

    /** The current chat as it would be saved or exported, or null when it has no entries. */
    fun currentChatSnapshot(): Chat? {
        if (entries.isEmpty()) return null
        val firstUser = entries.firstOrNull { it.kind == Kind.USER }
        val title = firstUser?.text?.trim()?.take(48)?.ifBlank { null } ?: "AI chat"
        return Chat(
            id = chatId,
            title = title,
            created = chatCreated,
            updated = System.currentTimeMillis(),
            entries = entries.takeLast(MAX_CHAT_ENTRIES).map { it.toChatEntry() },
            projectId = if (chatPrivate) null else currentProjectId,
        )
    }

    /**
     * Adds chats from an import file to the saved history. Private tabs cannot import because
     * imported chats are saved. Returns the number of chats kept.
     */
    fun importChats(incoming: List<Chat>): Int {
        if (chatPrivate || incoming.isEmpty()) return 0
        val projectIds = memories.projects().mapTo(HashSet()) { it.id }
        val now = System.currentTimeMillis()
        val cleaned = ArrayList<Chat>(incoming.size)
        for (c in incoming) {
            val list = c.entries.takeLast(MAX_CHAT_ENTRIES).mapNotNull { e ->
                val k = runCatching { Kind.valueOf(e.kind) }.getOrNull() ?: return@mapNotNull null
                e.copy(
                    kind = k.name,
                    text = e.text.take(MAX_IMPORT_TEXT),
                    detail = e.detail?.take(MAX_IMPORT_DETAIL),
                    route = e.route?.trim()?.take(300)?.ifBlank { null },
                    attempts = e.attempts.take(20).map { it.take(300) },
                    time = e.time.takeIf { it > 0 } ?: now,
                )
            }
            if (list.isEmpty()) continue
            val first = list.firstOrNull { it.kind == Kind.USER.name && it.text.isNotBlank() }
            val created = c.created.takeIf { it > 0 } ?: list.first().time
            val updated = c.updated.takeIf { it > 0 } ?: list.last().time
            cleaned.add(
                Chat(
                    id = c.id,
                    title = c.title.trim().take(80).ifBlank {
                        first?.text?.trim()?.take(48)?.ifBlank { null } ?: "Imported chat"
                    },
                    created = created,
                    updated = maxOf(updated, created),
                    entries = list,
                    projectId = c.projectId?.takeIf { it in projectIds },
                ),
            )
        }
        return chats.importAll(cleaned)
    }

    private fun LogEntry.toChatEntry(): ChatEntry =
        ChatEntry(kind.name, text, detail, route, attempts, time)

    /** A short transcript so a continued chat keeps some memory of what was said. */
    private fun transcriptOf(list: List<LogEntry>): String =
        list
            .filter { it.kind == Kind.USER || it.kind == Kind.ASSISTANT }
            .takeLast(12)
            .joinToString("\n") {
                (if (it.kind == Kind.USER) "User: " else "Assistant: ") + it.text.take(500)
            }

    private fun startFreshChat(
        privateTab: Boolean = inPrivateTab(),
        projectId: String? = currentProjectId,
    ) {
        runGen++
        agent?.reset()
        entries.clear()
        streaming = false
        streamingText = ""
        streamingReasoning = ""
        VideoHub.clear()
        PdfHub.clear()
        chatId = UUID.randomUUID().toString()
        chatCreated = System.currentTimeMillis()
        pendingContext = null
        chatPrivate = privateTab
        // Private chats are never filed in a saved project and never touch project memory.
        currentProjectId = if (privateTab) null else projectId?.takeIf { memories.project(it) != null }
    }

    /**
     * Keeps the chat of a private tab separate from normal chats: switching between a private
     * and a normal tab starts a fresh chat in the right mode. A private chat is kept in memory
     * only and is never written to the saved chat history.
     */
    fun syncChatContext(privateTab: Boolean) {
        if (privateTab == chatPrivate || running) return
        if (!chatPrivate) persistChat()
        startFreshChat(privateTab)
    }

    /**
     * Sends a message to the AI. hiddenNote is added for the AI only (it is not shown in the chat).
     */
    fun send(goal: String, hiddenNote: String? = null) {
        val a = agent ?: return
        if (running) return
        if (!prefs.agentEnabled) {
            entries.add(LogEntry(Kind.INFO, "The AI assistant is turned off (Settings > AI settings > Behaviour & privacy)."))
            return
        }
        val privateTab = inPrivateTab()
        if (privateTab && !prefs.aiInPrivate) {
            entries.add(LogEntry(Kind.INFO, "The AI is turned off in private tabs (Settings > AI settings > Behaviour & privacy)."))
            return
        }
        if (privateTab != chatPrivate) {
            if (!chatPrivate) persistChat()
            startFreshChat(privateTab)
        }
        val gen = ++runGen
        running = true
        DebugLog.i("AI", "Run started (private=" + privateTab + ")")
        entries.add(LogEntry(Kind.USER, goal))
        persistChat()
        val ctx = pendingContext
        pendingContext = null
        val note = if (hiddenNote == null) "" else "\n\n" + hiddenNote
        val full = if (ctx == null) {
            goal + note
        } else {
            "[Earlier in this conversation]\n" + ctx + "\n\n[New message]\n" + goal + note
        }
        val team = orchestrator
        job = viewModelScope.launch {
            try {
                if (store.teamMode == "team" && team != null) team.run(a, full) else a.run(full)
            } catch (e: CancellationException) {
                if (gen == runGen) entries.add(LogEntry(Kind.INFO, "Stopped."))
                throw e
            } catch (e: Exception) {
                DebugLog.e("AI", "Run failed: " + (e.message ?: e.toString()))
                if (gen == runGen) entries.add(LogEntry(Kind.ERROR, e.message ?: e.toString()))
            } finally {
                DebugLog.i("AI", "Run finished")
                running = false
                streaming = false
                streamingText = ""
                streamingReasoning = ""
                paused = false
                a.pauseRun(false)
                pending?.complete(false)
                pendingConfirm = null
                store.aliasOverride = null
                if (gen == runGen) {
                    persistChat()
                    // If the user switched between a normal and a private tab while the AI ran, move
                    // to a fresh chat of that kind (a private chat is never saved).
                    val nowPrivate = inPrivateTab()
                    if (nowPrivate != chatPrivate) syncChatContext(nowPrivate)
                }
            }
        }
    }

    fun stop() {
        // Hide the live reply at once; the cancelled request also gets its OkHttp call cancelled
        // in LlmRouter so it cannot keep streaming in the background.
        mainHandler.removeCallbacksAndMessages(null)
        streaming = false
        streamingText = ""
        streamingReasoning = ""
        job?.cancel()
    }

    fun pause() {
        paused = true
        agent?.pauseRun(true)
    }

    fun resume() {
        paused = false
        agent?.pauseRun(false)
    }

    // ---------------------------------------------------------------- retry and edit

    /**
     * Forgets everything from the message at this position on. The AI keeps a short memory of
     * what came before it.
     */
    private fun rewindTo(index: Int) {
        val before = entries.take(index)
        pendingContext = transcriptOf(before).ifBlank { null }
        agent?.reset()
        while (entries.size > index) entries.removeAt(entries.size - 1)
    }

    /** Throws away the last answer and asks the AI again with the same message. */
    fun retryLast() {
        if (running) return
        val u = entries.indexOfLast { it.kind == Kind.USER }
        if (u < 0) return
        val goal = entries[u].text
        rewindTo(u)
        send(
            goal,
            "[Retry] Your previous answer to this request was discarded. The page may already show part " +
                "of what you did: check it first, then give a better answer.",
        )
    }

    /** Replaces one of your messages and asks again; everything after it is discarded. */
    fun editAndResend(index: Int, text: String) {
        if (running || text.isBlank()) return
        if (index !in entries.indices || entries[index].kind != Kind.USER) return
        rewindTo(index)
        send(text.trim())
    }

    /** Replaces the text of a message without asking again (used for the AI's own replies). */
    fun editText(index: Int, text: String) {
        if (running || index !in entries.indices) return
        entries[index] = entries[index].copy(text = text)
        pendingContext = transcriptOf(entries.toList()).ifBlank { null }
        agent?.reset()
        persistChat()
    }

    fun newChat() {
        stop()
        persistChat()
        startFreshChat(inPrivateTab(), currentProjectId)
    }

    /** Starts a fresh chat filed in the given project (or unfiled when projectId is null). */
    fun newChatInProject(projectId: String?) {
        stop()
        persistChat()
        startFreshChat(inPrivateTab(), projectId)
    }

    /** Files the current normal chat in a project (or unfiled when projectId is null). */
    fun moveCurrentChatToProject(projectId: String?) {
        if (chatPrivate) return
        currentProjectId = projectId?.takeIf { memories.project(it) != null }
        if (entries.isNotEmpty()) persistChat()
    }

    /** Files any saved chat in a project (or unfiles it) from the chat history. */
    fun moveChatToProject(id: String, projectId: String?) {
        val target = projectId?.takeIf { memories.project(it) != null }
        if (id == chatId && !chatPrivate) {
            currentProjectId = target
            if (entries.isNotEmpty()) persistChat()
            return
        }
        val index = chats.chats.indexOfFirst { it.id == id }
        if (index < 0) return
        val updated = chats.chats[index].copy(projectId = target)
        if (updated == chats.chats[index]) return
        chats.upsert(updated)
    }

    fun openChat(c: Chat) {
        stop()
        runGen++
        persistChat()
        streaming = false
        streamingText = ""
        streamingReasoning = ""
        entries.clear()
        for (e in c.entries) {
            val k = runCatching { Kind.valueOf(e.kind) }.getOrNull() ?: continue
            entries.add(
                LogEntry(
                    k,
                    e.text,
                    e.detail,
                    e.route,
                    e.attempts,
                    e.time.takeIf { it > 0 } ?: c.updated,
                ),
            )
        }
        chatId = c.id
        chatCreated = c.created
        chatPrivate = inPrivateTab()
        currentProjectId = if (chatPrivate) null else c.projectId?.takeIf { memories.project(it) != null }
        agent?.reset()
        VideoHub.clear()
        PdfHub.clear()
        pendingContext = transcriptOf(entries.toList()).ifBlank { null }
    }

    fun deleteChat(id: String) {
        chats.delete(id)
        if (id == chatId) {
            stop()
            startFreshChat(inPrivateTab(), currentProjectId)
        }
    }

    // ---------------------------------------------------------------- projects and memory

    fun addProject(name: String, instructions: String): ChatProject? =
        memories.addProject(name, instructions)

    fun updateProject(id: String, name: String, instructions: String) {
        memories.updateProject(id, name, instructions)
    }

    fun deleteProject(id: String) {
        memories.deleteProject(id)
        chats.clearProject(id)
        if (currentProjectId == id) {
            currentProjectId = null
            if (!chatPrivate && entries.isNotEmpty()) persistChat()
        }
    }

    fun clearAllProjectsAndMemories() {
        memories.clearAll()
        chats.clearAllProjects()
        if (currentProjectId != null) {
            currentProjectId = null
            if (!chatPrivate && entries.isNotEmpty()) persistChat()
        }
    }

    fun addMemory(projectId: String?, text: String): MemoryItem? =
        memories.addMemory(projectId, text)

    fun updateMemory(projectId: String?, id: String, text: String): Boolean =
        memories.updateMemory(projectId, id, text)

    fun deleteMemory(projectId: String?, id: String): Boolean =
        memories.deleteMemory(projectId, id)

    // ---------------------------------------------------------------- settings

    fun setActive(name: String?) {
        activeAlias = name
        store.activeAlias = name
    }

    fun toggleDeepThink() {
        if (!deepThinkSupported) return
        prefs.chooseDeepThink(!prefs.deepThink)
    }

    fun saveSettings(providers: List<Provider>, newAliases: List<ModelAlias>) {
        store.providers = providers
        store.aliases = newAliases
        this.providers = providers
        aliases = newAliases
        embeddingTestStatus = ""
        RagEngine.clear()
        if (newAliases.none { it.name == activeAlias }) setActive(newAliases.firstOrNull()?.name)
    }

    fun chooseRagMode(mode: String) {
        val clean = RagModes.normalize(mode)
        ragMode = clean
        store.ragMode = clean
    }

    /** Tests every provider that has an embedding model, using the current unsaved fields. */
    fun testEmbeddings(providers: List<Provider> = store.providers) {
        if (embeddingTesting) return
        embeddingTesting = true
        embeddingTestStatus = "Testing embedding models..."
        viewModelScope.launch {
            try {
                embeddingTestStatus = embeddings.test(providers)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                embeddingTestStatus = "Embedding test failed: " + (e.message ?: e.toString())
            } finally {
                embeddingTesting = false
            }
        }
    }

    fun chooseTheme(mode: String) {
        themeMode = mode
        store.themeMode = mode
    }

    fun chooseAccent(key: String) {
        accent = key
        store.accent = key
    }

    fun chooseSearch(key: String, customUrl: String) {
        searchEngine = key
        store.searchEngine = key
        store.customSearchUrl = customUrl
        browser?.searchTemplate = store.searchTemplate()
    }

    fun saveShortcuts(list: List<Shortcut>) {
        shortcuts = list
        store.shortcuts = list
    }

    fun testMcp() {
        viewModelScope.launch {
            mcpStatus = "Connecting..."
            try {
                val lines = ArrayList<String>()
                val errors = LinkedHashMap<String, String>()
                val info = LinkedHashMap<String, McpConnectionInfo>()
                val servers = store.mcpServers.filter { it.enabled }
                val entries = hub.load(servers, verbose = true, errors = errors, info = info) { lines.add(it) }
                val byServer = entries.groupBy { it.serverId }
                mcpTools = servers.associate { s -> s.id to (byServer[s.id]?.map { it.tool } ?: emptyList()) }
                mcpErrors = errors
                val now = System.currentTimeMillis()
                val checked = servers.map { it.id }.toSet()
                if (checked.isNotEmpty()) {
                    store.mcpServers = store.mcpServers.map { s ->
                        if (s.id !in checked) s else applyCheckResult(s, now, info[s.id], errors[s.id])
                    }
                }
                refreshMcpAuthState()
                mcpRevision++
                mcpStatus = if (lines.isEmpty()) "No enabled servers." else lines.joinToString("\n")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.e("MCP", "Connection test failed", e)
                mcpStatus = friendlyNetworkError(e, "Connection test failed.", "the connector")
            }
        }
    }

    /** Runs a fresh handshake for one connector without reloading every other connector. */
    fun checkMcpServer(serverId: String) {
        if (serverId in mcpHealthChecking) return
        val server = store.mcpServers.firstOrNull { it.id == serverId } ?: return
        mcpHealthChecking = mcpHealthChecking + serverId
        hub.clear(serverId)
        viewModelScope.launch {
            val lines = ArrayList<String>()
            val errors = LinkedHashMap<String, String>()
            val info = LinkedHashMap<String, McpConnectionInfo>()
            try {
                val entries = hub.load(listOf(server), verbose = true, errors = errors, info = info) { lines.add(it) }
                val tools = entries.map { it.tool }
                mcpTools = mcpTools + (serverId to tools)
                mcpErrors = if (errors.containsKey(serverId)) mcpErrors + (serverId to errors.getValue(serverId))
                else mcpErrors - serverId
                val now = System.currentTimeMillis()
                store.mcpServers = store.mcpServers.map { s ->
                    if (s.id == serverId) applyCheckResult(s, now, info[serverId], errors[serverId]) else s
                }
                refreshMcpAuthState()
                mcpRevision++
                mcpStatus = lines.joinToString("\n").ifBlank {
                    if (errors[serverId] != null) "Health check failed for " + server.name + "."
                    else "Health check complete for " + server.name + "."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.e("MCP", "Health check failed", e)
                mcpErrors = mcpErrors + (serverId to friendlyNetworkError(e, "Health check failed.", "the server"))
                mcpStatus = "Health check failed for " + server.name + "."
                mcpRevision++
            } finally {
                mcpHealthChecking = mcpHealthChecking - serverId
            }
        }
    }

    private fun applyCheckResult(
        s: McpServer,
        checkedAt: Long,
        info: McpConnectionInfo?,
        error: String?,
    ): McpServer {
        val serverInfo = info?.let { i ->
            listOf(i.serverName, i.serverVersion).filter { it.isNotBlank() }.joinToString(" ")
        }.orEmpty()
        val note = error ?: when {
            info != null -> info.toolCount.toString() + if (info.toolCount == 1) " tool" else " tools"
            else -> ""
        }
        return s.copy(
            lastCheckedAt = checkedAt,
            lastCheckOk = info != null && error == null,
            protocolVersion = info?.protocolVersion?.ifBlank { s.protocolVersion } ?: s.protocolVersion,
            serverInfo = serverInfo.ifBlank { s.serverInfo },
            lastCheckNote = note,
        )
    }

    private companion object {
        const val MAX_CHAT_ENTRIES = 400
        const val MAX_IMPORT_TEXT = 200_000
        const val MAX_IMPORT_DETAIL = 50_000
    }
}
