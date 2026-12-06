package com.nousresearch.hermesmobile

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nousresearch.hermesmobile.data.*
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import java.net.URI
import java.net.ConnectException
import java.util.UUID

/**
 * The app's pages, laid out as Hermes Desktop does: the side menu holds the places you work in (Chats, Bots,
 * Capabilities, Messaging, Files, Cron, Memory); Settings ([MORE]) holds the rest, one page each.
 */
enum class MainSection {
    HOME, CHAT, BOTS, CAPABILITIES, MESSAGING, FILES, CRON, KANBAN, MEMORY,
    MORE, MODELS, VOICE, SERVER_SETTINGS, PROVIDERS, GATEWAYS, SYSTEM, PROFILES, NOTIFICATIONS, APPEARANCE, ASSISTANT, ABOUT
}

data class PendingBotModelSave(
    val original: BotProfileConfig,
    val updated: BotProfileConfig,
    val message: String
)

data class PendingCapabilityModelChange(
    val profile: String,
    val provider: String,
    val model: String,
    val message: String
)

data class PendingSessionModelChange(
    val runtimeSessionId: String,
    val profile: String,
    val provider: String,
    val model: String,
    val reasoning: String,
    val message: String
)

/** An open Edit dialog for saved connection [id]. */
data class ConnectionEditState(val id: String, val busy: Boolean = false, val error: String? = null)

private data class SessionModelPin(
    val profile: String,
    val provider: String,
    val model: String,
    val reasoning: String,
    val ensureOnNextPrompt: Boolean = true
)

data class HermesUiState(
    val savedConfig: GatewayConfig? = null,
    val connections: List<GatewayConfig> = emptyList(),
    val activeConnectionId: String? = null,
    /** The saved connection whose Edit dialog is open: busy while the new address is checked, its error stays there. */
    val connectionEdit: ConnectionEditState? = null,
    /** The connection as it was before the last edit, offered as Undo on its row until the next connection change. */
    val connectionUndo: GatewayConfig? = null,
    val connectionDiscovery: GatewayDiscovery? = null,
    val authLaunchUrl: String? = null,
    val status: GatewayStatus? = null,
    val connectionState: GatewayConnectionState = GatewayConnectionState.DISCONNECTED,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val error: String? = null,
    // Bot-first (2026-11-15): the app opens on the bots; Home (dashboard) and Chats stay reachable from the drawer.
    val section: MainSection = MainSection.BOTS,
    val profiles: List<HermesProfile> = emptyList(),
    val botRoster: List<RoutedBot> = emptyList(),
    val botRosterLoading: Boolean = false,
    val profileActionBusy: Boolean = false,
    val lastProfileExport: String? = null,
    val groupCapabilities: GroupCapabilities? = null,
    val groupRooms: List<GroupRoom> = emptyList(),
    /** Room id -> bot messages after the phone's last-seen marker (see RoomRead.listUnread). */
    val groupUnread: Map<String, Int> = emptyMap(),
    /** Room id -> newest message (preview + time) for the rooms list, from groups.log. */
    val groupPreviews: Map<String, com.nousresearch.hermesmobile.data.RoomPreview> = emptyMap(),
    val groupsLoading: Boolean = false,
    val groupError: String? = null,
    val activeGroup: ActiveGroupRoom? = null,
    /** "All channels" from the bots page: the rooms list takes the page over until back. */
    val channelsListOpen: Boolean = false,
    /** The full-screen Search palette covers the app. View-model state, not Compose state, so opening it reconciles. */
    val searchOpen: Boolean = false,
    /**
     * Bot details (P4), open over that bot's chat. View-model state like [searchOpen], so opening and closing it run the
     * chat-change reconcile; it lives only while the Chat page shows that bot's chat ([settleOverlays]).
     */
    val botDetails: com.nousresearch.hermesmobile.data.BotDetailsState? = null,
    /** A live voice call with the open bot chat (call screen over the chat), or null. */
    val voiceCall: com.nousresearch.hermesmobile.data.VoiceCallUi? = null,
    val groupActionBusy: Boolean = false,
    val pendingVoice: List<PendingVoiceNote> = emptyList(),
    val sessions: List<HermesSession> = emptyList(),
    val sessionsHasMore: Boolean = false,
    val sessionsLoadingMore: Boolean = false,
    val includeArchivedSessions: Boolean = false,
    val sessionSearchQuery: String = "",
    val sessionSearchResults: List<HermesSession> = emptyList(),
    val sessionSearchLoading: Boolean = false,
    val cronJobs: List<CronJob> = emptyList(),
    val cronDeliveryTargets: List<CronDeliveryTarget> = listOf(CronDeliveryTarget("local", "Local")),
    val cronBlueprints: List<AutomationBlueprint> = emptyList(),
    val cronRuns: Map<String, List<CronRun>> = emptyMap(),
    /** The Routines tab (option A): routine results of every bot on this server, as cards. */
    val routineFeed: com.nousresearch.hermesmobile.data.RoutineFeed.Feed = com.nousresearch.hermesmobile.data.RoutineFeed.Feed(),
    val routinesLoading: Boolean = false,
    /** Each bot's newest real message (routeKey -> text), from the same reads: the home row's line when the newest is [SILENT]. */
    val botLastLines: Map<String, String> = emptyMap(),
    val messaging: List<MessagingPlatform> = emptyList(),
    val pendingPairing: List<PairingUser> = emptyList(),
    val approvedPairing: List<PairingUser> = emptyList(),
    val webhooks: WebhookState = WebhookState(),
    val webhookReceipt: WebhookReceipt? = null,
    val selectedProfile: String = "default",
    val sessionProfileFilter: String = "all",
    val activeChat: ActiveChat? = null,
    /** Chats with something to show in their status dot (Desktop's sidebar dots), by stored session id. */
    val sessionDots: Map<String, com.nousresearch.hermesmobile.data.SessionDot> = emptyMap(),
    val loadingOlderMessages: Boolean = false,
    val tools: List<ToolActivity> = emptyList(),
    val chatDraft: String = "",
    val composerAttachments: List<ComposerAttachment> = emptyList(),
    val queuedPrompts: List<QueuedPrompt> = emptyList(),
    val reasoningText: String = "",
    val liveStatuses: List<LiveTaskStatus> = emptyList(),
    val artifactSuggestions: List<ArtifactSuggestion> = emptyList(),
    val sessionModelChoices: List<SessionModelChoice> = emptyList(),
    val sessionUsage: SessionUsage? = null,
    val modelOptionsLoading: Boolean = false,
    val interaction: ServerInteraction? = null,
    val interactionQueue: List<ServerInteraction> = emptyList(),
    /** Approval cards inline in the open bot chat: pending ones (answered here) and the ones answered on this phone. */
    val approvalCards: List<com.nousresearch.hermesmobile.data.ApprovalCards.Card> = emptyList(),
    val telegramOnboarding: TelegramOnboarding? = null,
    val botEditor: BotProfileConfig? = null,
    val botEditorLoadingProfile: String? = null,
    val botEditorSaving: Boolean = false,
    val pendingBotModelSave: PendingBotModelSave? = null,
    val capabilityProfile: String = "default",
    val capabilities: CapabilitySnapshot? = null,
    val capabilitiesLoading: Boolean = false,
    val capabilitySkillSearchResults: List<CapabilitySkill> = emptyList(),
    val capabilitySkillDetail: CapabilitySkillDocument? = null,
    val capabilityToolsetConfig: CapabilityToolsetConfig? = null,
    val capabilityOAuthFlow: CapabilityOAuthFlow? = null,
    val pendingCapabilityModelChange: PendingCapabilityModelChange? = null,
    val pendingSessionModelChange: PendingSessionModelChange? = null,
    val capabilityActionBusy: String? = null,
    val slashCompletions: List<SlashCompletion> = emptyList(),
    val slashReplaceFrom: Int = 1,
    /** The `/…` text the palette is answering; null hides it. */
    val slashQuery: String? = null,
    val slashLoading: Boolean = false,
    val commandOutput: CommandOutput? = null,
    val snackbar: String? = null,
    /** The Kanban plugin is active for the selected profile and its boards answer; false hides every Kanban entry. */
    val kanbanAvailable: Boolean = false,
    val kanbanBoards: KanbanBoards? = null,
    /** The board on screen (slug); blank until the boards load. */
    val kanbanBoard: String = "",
    val kanbanSnapshot: KanbanBoardSnapshot? = null,
    val kanbanLoading: Boolean = false,
    val kanbanError: String? = null,
    /** The card whose detail sheet is open. */
    val kanbanTaskId: String? = null,
    val kanbanTask: KanbanTaskDetail? = null,
    val kanbanBusy: Boolean = false
)

/** Display-only result of a slash command, shown in a sheet over the chat. */
data class CommandOutput(val command: String, val output: String)

/** What the bots page hands to a bot's chat once it opens: a voice note (Talk to …) or a message tapped on a Routines card. */
internal sealed interface BotSend {
    data class Voice(val file: java.io.File, val durationMs: Long) : BotSend
    /** [onSent] runs once the outbox has the message (never when it was dropped). */
    class Text(val text: String, val onSent: () -> Unit) : BotSend
}

/**
 * What [state] shows, for [com.nousresearch.hermesmobile.data.ChatChange]: page, open chat (a writable bot chat or
 * not), open room, channels list, Search palette, connection. [epoch] counts ended connections. Search covers the Chat
 * page, so while it is open no chat is on screen.
 */
internal fun chatViewOf(state: HermesUiState, epoch: Long): com.nousresearch.hermesmobile.data.ChatView {
    val chat = state.activeChat
    return com.nousresearch.hermesmobile.data.ChatView(
        epoch = epoch,
        connection = state.activeConnectionId,
        section = state.section.name,
        chatPage = state.section == MainSection.CHAT && !state.searchOpen && state.botDetails == null,
        storedSessionId = chat?.storedSessionId,
        runtimeSessionId = chat?.runtimeSessionId,
        profile = chat?.profile,
        botChat = chat != null && com.nousresearch.hermesmobile.ui.screens.botChatProfile(chat, state.profiles) != null,
        readOnly = chat?.readOnly == true,
        room = state.activeGroup?.room?.roomId,
        channelsList = state.channelsListOpen,
        search = state.searchOpen,
        details = state.botDetails?.profile
    )
}

/**
 * The pages that only make sense over another one, closed once that one is gone (run by the reconcile before it reads
 * the view): the channels list belongs to the bots page, and Bot details to its bot's chat on the Chat page.
 */
internal fun settleOverlays(state: HermesUiState): HermesUiState {
    var next = state
    if (next.channelsListOpen && next.section != MainSection.BOTS) next = next.copy(channelsListOpen = false)
    val details = next.botDetails
    if (details != null) {
        val chat = next.activeChat
        val botChat = chat != null && com.nousresearch.hermesmobile.ui.screens.botChatProfile(chat, next.profiles) != null
        if (!com.nousresearch.hermesmobile.data.BotDetails.stillOpen(details.profile, next.section == MainSection.CHAT, chat?.profile, botChat)) {
            next = next.copy(botDetails = null)
        }
    }
    return next
}

class HermesViewModel(application: Application) : AndroidViewModel(application), HermesGatewayListener {
    private val store = GatewayConfigStore(application)
    private val composerStore = ChatComposerStore(application)
    /** Saves a chat's draft only once that chat's own draft is on screen (Shomer t_478c28f5). */
    private val composerKeeper = com.nousresearch.hermesmobile.data.ComposerKeeper(composerStore)
        .also { keeper -> keeper.onSaveFailed = { onMain { uiState = uiState.copy(error = string(R.string.draft_save_failed)) } } }
    /**
     * Every message you send, from the moment you press send until the gateway confirms it (Tzvi 2026-11-15, Shomer
     * t_478c28f5): one per process, on disk, never written by the composer. The open chat's queue lane is drawn from it.
     */
    private val onOutboxChange: () -> Unit = { onMain { refreshOutboxView() } }
    /** The disk refused to record what happened to a message: the chat says so (Tzvi 2026-11-15, Shomer t_737920a6). */
    private val onOutboxWriteFailed: (Throwable) -> Unit = { onMain { uiState = uiState.copy(error = string(R.string.outbox_write_failed)) } }
    private val outbox = com.nousresearch.hermesmobile.data.Outboxes.get(application)
        .also { box -> box.onChange = onOutboxChange; box.onWriteFailed = onOutboxWriteFailed }
    /** Photos queued on legacy runtimes that no turn took yet; on the phone, so a kill does not forget them (t_3d8c0eca). */
    private val legacyImages = LegacyImageLedger(PrefsLegacyImageDisk(application))
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun onMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block() else mainHandler.post(block)
    }
    private var repository: HermesRepository? = null
    private var readyWaiter: CompletableDeferred<Unit>? = null

    private var navigationGeneration = 0L
    private var kanbanAvailabilityGeneration = 0L
    private var kanbanBoardGeneration = 0L
    private var botEditorGeneration = 0L
    private var refreshGeneration = 0L
    private var searchGeneration = 0L
    private var sessionSearchJob: Job? = null
    private var composerSaveJob: Job? = null
    private var slashCompletionJob: Job? = null
    private var slashCatalogJob: Job? = null
    /** `commands.catalog` of one runtime session; an empty catalog marks a gateway without it. */
    private var slashCatalog: Pair<String, SlashCatalog>? = null
    private var groupPollingJob: Job? = null
    private val liveSessions = com.nousresearch.hermesmobile.data.LiveSessions()
    private var liveSessionsJob: Job? = null
    private val liveSessionsPoke = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var groupGeneration = 0L
    private var telegramOnboardingPollingJob: Job? = null
    private var nativeAuthJob: Job? = null
    private var appForeground = true
    private var environmentJob: Job? = null
    private var queueHandoffJob: Job? = null
    private var networkOnline = true
    private var transportGeneration = 0L
    private var connectionJob: Job? = null
    private var connectionGeneration = 0L
    private var capabilitiesGeneration = 0L
    private var capabilityOAuthJob: Job? = null

    val avatarAssets = mutableStateMapOf<String, String>()
    private val avatarMissing = mutableSetOf<String>()
    private val avatarLoading = mutableSetOf<String>()
    private val avatarCacheOrder = ArrayDeque<String>()
    private var avatarCacheClearedAt = 0L
    /** A voice note recorded on the bots page ("Talk to …"): sent only by the chat open it started. */
    private val pendingTalk = com.nousresearch.hermesmobile.data.PendingTalkSlot<BotSend, com.nousresearch.hermesmobile.data.ChatView> { (it as? BotSend.Voice)?.file?.delete() }
    /** Which approvals are cards in the bot chat on screen, which wait for an opening chat, and which keep the dialog. */
    private val approvalRouter = com.nousresearch.hermesmobile.data.InlineApprovalRouter<ServerInteraction>(
        idOf = { it.requestId }, methodOf = { it.method }, sessionOf = { it.params.optString("session_id") }
    )
    /** The one per-chat reconcile; see [reconcileChatChange]. Declared before [uiState] because its setter uses it. */
    private val chatChange = com.nousresearch.hermesmobile.data.ChatChange(approvalRouter, pendingTalk)
    /** Counts ended connections (disconnect, switch, sign-out): their approvals and recordings are dead. */
    private var connectionEpoch = 0L
    /** Off while the view model is being constructed (the members the reconcile uses are not all set yet). */
    private var chatChangeArmed = false
    private var reconcilingChatChange = false

    private val streamBuffer = StringBuilder()
    private var streamFlushJob: Job? = null
    // A session-scoped model pick must survive the lazy first-turn agent build.
    // The backend config.set call is authoritative; this pin additionally fences
    // stale session.info frames and reasserts the choice immediately before turn 1.
    private val sessionModelPins = mutableMapOf<String, SessionModelPin>()

    var streamingText by mutableStateOf("")
        private set

    private val initialStoreLoad = store.loadSnapshotResult()
    private val initialStoreSnapshot = (initialStoreLoad as? GatewayStoreLoadResult.Loaded)?.snapshot ?: GatewayStoreSnapshot()

    private var uiStateValue by mutableStateOf(
        HermesUiState(
            savedConfig = initialStoreSnapshot.active,
            connections = initialStoreSnapshot.connections,
            activeConnectionId = initialStoreSnapshot.active?.id,
            selectedProfile = initialStoreSnapshot.active?.selectedProfile ?: "default",
            capabilityProfile = initialStoreSnapshot.active?.selectedProfile ?: "default",
            error = (initialStoreLoad as? GatewayStoreLoadResult.Invalid)?.message
        )
    )

    /**
     * The screen's state. Every write goes through this setter, so every change of the open chat, page, room, channels
     * list or connection — whichever path made it — runs [reconcileChatChange]. No navigation path reconciles on its own.
     */
    var uiState: HermesUiState
        get() = uiStateValue
        private set(value) {
            uiStateValue = value
            if (chatChangeArmed && !reconcilingChatChange && chatChange.differs(chatViewOf(value, connectionEpoch))) reconcileChatChange()
        }

    init {
        // The Groups list shows saved rows at once; the network refresh only replaces them.
        roomCache()?.loadList()?.let { saved ->
            uiState = uiState.copy(
                groupRooms = com.nousresearch.hermesmobile.data.RoomPreviews.sorted(saved.rooms.filter { it.active }, saved.previews),
                groupPreviews = saved.previews
            )
        }
        initialStoreSnapshot.active?.let { cfg ->
            if (cfg.baseUrl.isNotBlank() && cfg.hasCredential) connect(cfg, silent = true)
        }
    }

    fun discoverConnection(label: String, baseUrl: String, extraHeaders: Map<String, String> = emptyMap()) {
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null, connectionDiscovery = null)
            runCatching {
                val canonicalUrl = GatewayUrlPolicy.canonical(baseUrl)
                val uri = URI(canonicalUrl)
                val draft = GatewayConfig(
                    id = UUID.randomUUID().toString(),
                    label = label.trim().ifBlank { GatewayUrlPolicy.defaultLabel(uri) },
                    baseUrl = canonicalUrl,
                    authMode = GatewayAuthMode.NONE,
                    extraHeaders = extraHeaders
                )
                HermesAuthClient(draft.baseUrl, draft.extraHeaders).discover(draft)
            }.onSuccess { discovery ->
                val normalized = if (!discovery.status.authRequired) {
                    discovery.copy(draft = discovery.draft.copy(authMode = GatewayAuthMode.NONE))
                } else discovery
                uiState = uiState.copy(loading = false, connectionDiscovery = normalized, error = null)
            }.onFailure { t ->
                val canonical = runCatching { GatewayUrlPolicy.normalize(baseUrl) }.getOrDefault(baseUrl.trim())
                uiState = uiState.copy(loading = false, error = connectionErrorMessage(t, canonical))
            }
        }
    }

    fun cancelConnectionSetup() {
        nativeAuthJob?.cancel()
        nativeAuthJob = null
        uiState = uiState.copy(connectionDiscovery = null, authLaunchUrl = null, error = null)
    }

    fun consumeAuthLaunchUrl() {
        uiState = uiState.copy(authLaunchUrl = null)
    }

    fun cancelNativeSignIn(message: String) {
        nativeAuthJob?.cancel()
        nativeAuthJob = null
        uiState = uiState.copy(authLaunchUrl = null, loading = false, error = message)
    }

    fun connectDiscoveredWithoutAuth() {
        val discovery = uiState.connectionDiscovery ?: return
        connect(discovery.draft.copy(authMode = GatewayAuthMode.NONE))
    }

    fun connectWithSessionToken(token: String) {
        val discovery = uiState.connectionDiscovery ?: return
        val value = token.trim()
        if (value.isBlank()) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_need_token))
            return
        }
        connect(discovery.draft.copy(authMode = GatewayAuthMode.SESSION_TOKEN, token = value))
    }

    fun connectWithPassword(username: String, password: String, provider: String? = null) {
        val discovery = uiState.connectionDiscovery ?: return
        val passwordProvider = provider?.takeIf { it.isNotBlank() }
            ?: discovery.passwordProviders.firstOrNull()?.name
            ?: discovery.status.authProviders.firstOrNull { it == "basic" }
            ?: "basic"
        if (username.isBlank() || password.isBlank()) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_need_login))
            return
        }
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val cookie = HermesAuthClient(discovery.draft.baseUrl, discovery.draft.extraHeaders)
                    .passwordLogin(passwordProvider, username, password)
                discovery.draft.copy(
                    authMode = GatewayAuthMode.BASIC,
                    cookieHeader = cookie,
                    authProvider = passwordProvider
                )
            }.onSuccess { connect(it) }
                .onFailure { uiState = uiState.copy(loading = false, error = it.message) }
        }
    }

    fun startNativeSignIn(provider: String? = null) {
        val discovery = uiState.connectionDiscovery ?: return
        if (!discovery.status.supportsNativePkce) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_no_pkce))
            return
        }
        nativeAuthJob?.cancel()
        nativeAuthJob = viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching {
                val request = NativePkceCoordinator.begin(
                    scope = this,
                    baseUrl = discovery.draft.baseUrl,
                    provider = provider?.takeIf { it.isNotBlank() }
                )
                uiState = uiState.copy(authLaunchUrl = request.authorizeUrl)
                val code = withTimeout(185_000) { request.callback.await() }
                val tokens = HermesAuthClient(discovery.draft.baseUrl, discovery.draft.extraHeaders)
                    .exchangeNativeCode(code, request.verifier, request.redirectUri)
                discovery.draft.copy(
                    authMode = GatewayAuthMode.NATIVE_PKCE,
                    nativeTokens = tokens,
                    authProvider = tokens.provider.ifBlank { provider.orEmpty() }
                )
            }.onSuccess { connect(it) }
                .onFailure { uiState = uiState.copy(loading = false, authLaunchUrl = null, error = it.message) }
        }
    }

    fun onEnvironmentChanged(screen: Boolean, online: Boolean, networkChanged: Boolean = false) {
        // A live call keeps the gateway socket up with the screen off (its microphone service keeps the process alive).
        screenForeground = screen
        val foreground = screen || voiceEngine != null
        val becameAvailable = foreground && online && (!appForeground || !networkOnline || networkChanged)
        appForeground = foreground
        networkOnline = online
        // Back on screen with a card waiting in the open chat: its approval notice is redundant now.
        if (screen) clearNoticesOfShownCards()
        environmentJob?.cancel()
        // Going to the background suspends the socket: the queue is handed off first, for a few seconds at most.
        val handoff = if (!foreground) handOffQueue() ?: queueHandoffJob?.takeIf { it.isActive } else null
        if (handoff == null) repository?.gateway?.setEnvironment(foreground, online, networkChanged)
        else environmentJob = viewModelScope.launch {
            withTimeoutOrNull(QUEUE_HANDOFF_MS) { handoff.join() }
            repository?.gateway?.setEnvironment(appForeground, networkOnline, networkChanged)
        }
        if (!foreground) {
            persistComposerSoon(immediate = true)
            liveSessionsJob?.cancel()
            gatewayApprovalsJob?.cancel()
            groupPollingJob?.cancel()
            telegramOnboardingPollingJob?.cancel()
        } else if (becameAvailable) {
            startLiveSessions()
            startGatewayApprovals()
            if (uiState.section == MainSection.BOTS) uiState.activeGroup?.let { startGroupPolling(it.room.roomId, groupGeneration) }
            if (uiState.section == MainSection.MESSAGING) uiState.telegramOnboarding?.takeUnless { it.status.lowercase() in setOf("ready", "expired", "cancelled", "failed", "error") }?.let { pollTelegramOnboarding(uiState.selectedProfile, it) }
        }
    }

    fun featureRepository(): HermesRepository? = repository

    fun connect(config: GatewayConfig, silent: Boolean = false) {
        val generation = ++connectionGeneration
        connectionJob?.cancel()
        connectionJob = viewModelScope.launch {
            val wasStoredBeforeConnect = store.snapshot().connections.any { it.id == config.id }
            uiState = uiState.copy(
                loading = !silent,
                error = null,
                savedConfig = config,
                activeConnectionId = config.id,
                selectedProfile = config.selectedProfile.ifBlank { "default" },
                capabilityProfile = config.selectedProfile.ifBlank { "default" }
            )
            try {
                val canonicalUrl = GatewayUrlPolicy.canonical(config.baseUrl)
                var working = config.copy(baseUrl = canonicalUrl)
                val authClient = HermesAuthClient(working.baseUrl, working.extraHeaders)
                val status = authClient.status()
                if (status.authRequired && (working.authMode == GatewayAuthMode.NONE || !working.hasCredential)) {
                    val discovery = authClient.discover(working)
                    uiState = uiState.copy(loading = false, connectionState = GatewayConnectionState.DISCONNECTED, connectionDiscovery = discovery)
                    return@launch
                }
                if (working.nativeTokens.usable && working.nativeTokens.needsRefresh()) {
                    val refresh = working.nativeTokens.refreshToken
                    if (refresh.isBlank()) throw IllegalStateException("La sesión de Hermes ha caducado; inicia sesión de nuevo")
                    val tokens = authClient.refreshNative(refresh)
                    working = working.copy(nativeTokens = tokens, authProvider = tokens.provider.ifBlank { working.authProvider })
                }

                repository?.gateway?.close()
                repository = null
                // Existing trusted connections may persist cookie/token rotation after a protected
                // REST proof; brand-new connections still wait for gateway.ready before first save.
                var mayPersistAuthUpdates = wasStoredBeforeConnect
                val rest = HermesRestClient(
                    initialConfig = working,
                    onConfigUpdated = { updated ->
                        // A successful REST probe is not enough to persist credentials. Cookie/token
                        // rotations are saved only after this connection has completed gateway.ready.
                        viewModelScope.launch {
                            if (generation == connectionGeneration && mayPersistAuthUpdates) {
                                persistActiveConfig(updated, makeActive = true)
                            }
                        }
                    },
                    onAuthExpired = { message ->
                        viewModelScope.launch(Dispatchers.Main.immediate) {
                            if (generation == connectionGeneration && mayPersistAuthUpdates) {
                                requireReauthentication(message)
                            }
                        }
                    }
                )
                if (status.authRequired) {
                    // Public /api/status is not an auth proof. Verify the protected plane before
                    // opening the socket so stale cookies/tokens fail with a useful error.
                    rest.profiles()
                }
                val guardedListener = listenerFor(generation) { mayPersistAuthUpdates = true }
                val gateway = HermesGatewayClient(
                    working,
                    guardedListener,
                    wsTicketProvider = { if (status.authRequired) rest.wsTicket() else null }
                )
                repository = HermesRepository(working, rest, gateway, legacyImages)
                if (generation != connectionGeneration) return@launch
                uiState = uiState.copy(status = status, error = null, connectionDiscovery = null, authLaunchUrl = null)
                readyWaiter = CompletableDeferred()
                gateway.setEnvironment(appForeground, networkOnline)
                gateway.connect()
                try { withTimeout(25_000) { readyWaiter?.await() } }
                catch (_: TimeoutCancellationException) {
                    // The transport owns bounded retries; a slow network must not destroy it.
                    if (generation == connectionGeneration) uiState = uiState.copy(loading = false)
                    return@launch
                }
                if (generation != connectionGeneration) return@launch

                mayPersistAuthUpdates = true
                val persisted = rest.currentConfig().copy(selectedProfile = uiState.selectedProfile)
                persistActiveConfig(persisted, makeActive = true)
                refreshAll()
            } catch (t: Throwable) {
                if (generation != connectionGeneration) return@launch
                repository?.gateway?.close()
                repository = null
                val authRejected = (t as? HermesHttpException)?.status == 401 || (t as? GatewayAuthException)?.status == 401
                val discovery = if (authRejected) {
                    val cleared = config.copy(
                        authMode = GatewayAuthMode.NONE,
                        token = "",
                        cookieHeader = "",
                        nativeTokens = NativeTokenSet(),
                        authProvider = ""
                    )
                    if (wasStoredBeforeConnect) store.save(cleared, makeActive = true)
                    runCatching { HermesAuthClient(cleared.baseUrl, cleared.extraHeaders).discover(cleared) }.getOrNull()
                } else null
                val snapshot = store.snapshot()
                uiState = uiState.copy(
                    savedConfig = snapshot.active ?: config,
                    connections = snapshot.connections,
                    activeConnectionId = snapshot.active?.id ?: config.id,
                    loading = false,
                    connectionState = if (discovery != null) GatewayConnectionState.DISCONNECTED else GatewayConnectionState.FAILED,
                    connectionDiscovery = discovery,
                    error = if (authRejected) "La sesión de Hermes ha caducado. Inicia sesión de nuevo." else connectionErrorMessage(t, config.baseUrl)
                )
            }
        }
    }

    private fun connectionErrorMessage(t: Throwable, baseUrl: String): String {
        val root = generateSequence(t) { it.cause }.last()
        val original = t.message.orEmpty().ifBlank { root.message.orEmpty() }
        val isConnectFailure = root is ConnectException || original.contains("failed to connect", ignoreCase = true) ||
            original.contains("connect timed out", ignoreCase = true)
        if (isConnectFailure) {
            val host = runCatching { URI(baseUrl).host }.getOrNull().orEmpty()
            return "No se puede alcanzar Hermes en $baseUrl. " +
                if (GatewayUrlPolicy.isPrivateOrLocalHost(host)) {
                    "Comprueba que el móvil está en la misma red y que Hermes escucha en 0.0.0.0 (o en $host), no solo en 127.0.0.1. " +
                        "Para una instalación CLI remota: hermes serve --host 0.0.0.0 --port 9119. Error: ${original.ifBlank { "conexión rechazada" }}"
                } else {
                    "Comprueba la URL, DNS/firewall y que el gateway esté escuchando. Error: ${original.ifBlank { "conexión rechazada" }}"
                }
        }
        return original.ifBlank { "No se pudo conectar con Hermes" }
    }

    private fun listenerFor(generation: Long, onReady: () -> Unit = {}): HermesGatewayListener = object : HermesGatewayListener {
        private fun dispatch(action: () -> Unit) {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (generation == connectionGeneration) action()
            }
        }
        override fun onConnectionState(state: GatewayConnectionState, error: String?) = dispatch {
            this@HermesViewModel.onConnectionState(state, error)
        }
        override fun onGatewayReady(payload: JSONObject) = dispatch {
            onReady()
            this@HermesViewModel.onGatewayReady(payload)
        }
        override fun onAuthenticationExpired() = dispatch {
            requireReauthentication("La sesión de Hermes ha caducado. Inicia sesión de nuevo.")
        }
        override fun onEvent(type: String, payload: JSONObject) = dispatch {
            this@HermesViewModel.onEvent(type, payload)
        }
        override fun onServerRequest(request: ServerInteraction) = dispatch {
            this@HermesViewModel.onServerRequest(request)
        }
    }

    private fun persistActiveConfig(config: GatewayConfig, makeActive: Boolean) {
        store.save(config, makeActive = makeActive)
        val snapshot = store.snapshot()
        uiState = uiState.copy(
            savedConfig = if (makeActive) config else uiState.savedConfig,
            connections = snapshot.connections,
            activeConnectionId = snapshot.active?.id
        )
    }

    fun disconnect(clearSaved: Boolean = false) {
        persistCurrentComposerNow()
        // The screen's draft belongs to no chat from here; a send still going out settles itself in the outbox.
        composerKeeper.beginLoad()
        connectionGeneration += 1
        // The connection ends: its approvals and any waiting "Talk to …" note are dead (reconciled in navigate()).
        connectionEpoch += 1
        navigate()
        // Every network action is a ViewModel child. Cancelling existing children here gives
        // gateway switches a hard isolation boundary in addition to generation/repository guards.
        viewModelScope.coroutineContext.cancelChildren()
        searchGeneration += 1
        streamFlushJob?.cancel()
        sessionSearchJob?.cancel()
        groupPollingJob?.cancel()
        telegramOnboardingPollingJob?.cancel()
        nativeAuthJob?.cancel()
        liveSessionsJob?.cancel()
        gatewayApprovalsJob?.cancel()
        gatewayApprovalsUnsupported.clear()
        gatewayApprovalsAnswered.clear()
        liveSessions.clear()
        groupGeneration += 1
        clearAvatarCache()
        avatarLoading.clear()
        resetStream()
        readyWaiter?.cancel()
        readyWaiter = null
        repository?.gateway?.close()
        repository = null
        if (clearSaved) store.clear()
        val snapshot = store.snapshot()
        uiState = HermesUiState(
            savedConfig = snapshot.active,
            connections = snapshot.connections,
            activeConnectionId = snapshot.active?.id,
            selectedProfile = snapshot.active?.selectedProfile ?: "default",
            capabilityProfile = snapshot.active?.selectedProfile ?: "default"
        )
    }

    fun switchConnection(id: String) {
        val target = store.snapshot().connections.firstOrNull { it.id == id } ?: return
        if (uiState.connectionState == GatewayConnectionState.CONNECTED && uiState.activeConnectionId == id) return
        disconnect(clearSaved = false)
        store.setActive(id)
        connect(target, silent = false)
    }

    private fun removePushConnection(id: String) {
        val accounts = runCatching { com.nousresearch.hermesmobile.push.PushStore(getApplication()).forgetConnection(id) }.getOrDefault(emptyList())
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            accounts.forEach { runCatching { com.nousresearch.hermesmobile.push.PushClient.call(it, "device.revoke") } }
        }
    }

    fun forgetConnection(id: String) {
        val folders = getApplication<android.app.Application>().getSharedPreferences("chat_folders", android.content.Context.MODE_PRIVATE)
        val editor = folders.edit()
        folders.all.keys.filter { runCatching { JSONArray(it).optString(0) == id }.getOrDefault(false) }.forEach { editor.remove(it) }
        editor.apply()
        removePushConnection(id)
        val wasActive = uiState.activeConnectionId == id
        if (wasActive) disconnect(clearSaved = false)
        store.remove(id)
        val snapshot = store.snapshot()
        uiState = uiState.copy(
            savedConfig = snapshot.active,
            connections = snapshot.connections,
            activeConnectionId = snapshot.active?.id,
            selectedProfile = snapshot.active?.selectedProfile ?: "default",
            capabilityProfile = snapshot.active?.selectedProfile ?: "default",
            connectionEdit = uiState.connectionEdit?.takeIf { it.id != id },
            connectionUndo = uiState.connectionUndo?.takeIf { it.id != id },
            snackbar = string(R.string.i18n_vm_conn_removed)
        )
    }

    fun addAnotherConnection() {
        disconnect(clearSaved = false)
        uiState = uiState.copy(savedConfig = null, activeConnectionId = null, connectionDiscovery = null)
    }

    private var connectionEditJob: Job? = null

    /** Opens the Edit dialog for saved connection [id] (name, address, port). */
    fun startConnectionEdit(id: String) {
        if (store.snapshot().connections.none { it.id == id }) return
        connectionEditJob?.cancel()
        uiState = uiState.copy(connectionEdit = ConnectionEditState(id))
    }

    /** Cancel: nothing was saved; a check still running is dropped. */
    fun cancelConnectionEdit() {
        connectionEditJob?.cancel()
        connectionEditJob = null
        uiState = uiState.copy(connectionEdit = null)
    }

    /**
     * Saves an edit of connection [id] in place (Tzvi 2026-11-24). Same id, so its drafts, outbox, folders, push
     * accounts and chats stay with it. A new address is saved only after it answers as Hermes (/api/status); until
     * then the old entry is untouched and Cancel leaves it so. The sign-in follows the edit per [ConnectionEdit.keepsSignIn].
     */
    fun saveConnectionEdit(id: String, label: String, address: String, port: String) {
        val previous = store.snapshot().connections.firstOrNull { it.id == id } ?: return cancelConnectionEdit()
        val newUrl = try {
            ConnectionEdit.compose(address, port)
        } catch (t: IllegalArgumentException) {
            uiState = uiState.copy(connectionEdit = ConnectionEditState(id, error = connectionEditProblem(t)))
            return
        }
        val updated = ConnectionEdit.apply(previous, label, newUrl)
        connectionEditJob?.cancel()
        if (!ConnectionEdit.addressChanged(previous.baseUrl, newUrl)) {
            commitConnectionEdit(previous, updated, addressChanged = false)
            return
        }
        connectionEditJob = viewModelScope.launch {
            uiState = uiState.copy(connectionEdit = ConnectionEditState(id, busy = true))
            val probe: Result<GatewayStatus> = try {
                Result.success(withTimeout(CONNECTION_EDIT_PROBE_MS) {
                    HermesAuthClient(updated.baseUrl, updated.extraHeaders).status()
                })
            } catch (t: TimeoutCancellationException) {
                Result.failure(java.net.ConnectException("connect timed out"))
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (uiState.connectionEdit?.id != id) return@launch
            val status = probe.getOrElse { t ->
                uiState = uiState.copy(connectionEdit = ConnectionEditState(id, error = string(R.string.conn_edit_unreachable, updated.baseUrl,
                    t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)))
                return@launch
            }
            if (!ConnectionEdit.looksLikeHermes(status)) {
                uiState = uiState.copy(connectionEdit = ConnectionEditState(id, error = string(R.string.conn_edit_not_hermes, updated.baseUrl)))
                return@launch
            }
            // Re-read the entry: a cookie may have rotated while the check ran (the edit applies on top of it); one
            // forgotten meanwhile is not brought back.
            val current = store.snapshot().connections.firstOrNull { it.id == id }
            if (current == null) {
                uiState = uiState.copy(connectionEdit = null)
                return@launch
            }
            commitConnectionEdit(current, ConnectionEdit.apply(current, label, newUrl), ConnectionEdit.addressChanged(current.baseUrl, newUrl))
        }
    }

    /** Undo the last edit: the connection goes back to its old name, address and sign-in (no check: it is where it was). */
    fun undoConnectionEdit() {
        val previous = uiState.connectionUndo ?: return
        val current = store.snapshot().connections.firstOrNull { it.id == previous.id }
        if (current == null) {
            uiState = uiState.copy(connectionUndo = null)
            return
        }
        connectionEditJob?.cancel()
        commitConnectionEdit(current, previous, addressChanged = ConnectionEdit.addressChanged(current.baseUrl, previous.baseUrl), undo = true)
    }

    private fun commitConnectionEdit(previous: GatewayConfig, updated: GatewayConfig, addressChanged: Boolean, undo: Boolean = false) {
        val id = previous.id
        val storeActive = store.snapshot().activeId == id
        store.save(updated, makeActive = storeActive)
        // Per-server state from the old address goes: the cached group rooms (their seqs belong to that backend).
        // The socket's own state (canonical wire revisions, live sessions, approvals) is rebuilt by the reconnect.
        if (addressChanged) {
            runCatching { com.nousresearch.hermesmobile.data.RoomCache(java.io.File(getApplication<Application>().filesDir, "room_cache"), id).clear() }
        }
        val open = uiState.activeConnectionId == id
        if (open && addressChanged) {
            disconnect(clearSaved = false)
            connect(updated, silent = false)
        }
        val snapshot = store.snapshot()
        uiState = uiState.copy(
            connections = snapshot.connections,
            savedConfig = if (uiState.savedConfig?.id == id) updated else uiState.savedConfig,
            connectionEdit = null,
            connectionUndo = if (undo || previous == updated) null else previous,
            snackbar = string(if (undo) R.string.conn_edit_undone else R.string.conn_edit_saved)
        )
    }

    private fun connectionEditProblem(t: Throwable): String = when ((t as? ConnectionEdit.EditException)?.problem) {
        ConnectionEdit.Problem.BAD_PORT -> string(R.string.conn_edit_bad_port)
        ConnectionEdit.Problem.PORT_CONFLICT -> string(R.string.conn_edit_port_conflict)
        ConnectionEdit.Problem.BAD_ADDRESS -> string(R.string.conn_edit_bad_address)
        null -> t.message ?: string(R.string.conn_edit_bad_address)
    }

    private fun roomCache(): com.nousresearch.hermesmobile.data.RoomCache? =
        (uiState.activeConnectionId ?: uiState.savedConfig?.id)?.let {
            com.nousresearch.hermesmobile.data.RoomCache(java.io.File(getApplication<android.app.Application>().filesDir, "room_cache"), it)
        }

    fun signOutActive() {
        roomCache()?.clear()
        uiState.activeConnectionId?.let { removePushConnection(it) }
        requireReauthentication(null)
    }

    private fun requireReauthentication(reason: String?) {
        val current = uiState.savedConfig ?: return
        val cleared = current.copy(
            authMode = GatewayAuthMode.NONE,
            token = "",
            cookieHeader = "",
            nativeTokens = NativeTokenSet(),
            authProvider = ""
        )
        disconnect(clearSaved = false)
        store.save(cleared, makeActive = true)
        val snapshot = store.snapshot()
        uiState = HermesUiState(
            savedConfig = cleared,
            connections = snapshot.connections,
            activeConnectionId = cleared.id,
            selectedProfile = cleared.selectedProfile,
            capabilityProfile = cleared.selectedProfile,
            loading = true,
            error = reason
        )
        viewModelScope.launch {
            runCatching { HermesAuthClient(cleared.baseUrl, cleared.extraHeaders).discover(cleared) }
                .onSuccess { discovery ->
                    uiState = uiState.copy(loading = false, connectionDiscovery = discovery, error = reason)
                }
                .onFailure { t -> uiState = uiState.copy(loading = false, error = reason ?: t.message) }
        }
    }

    /**
     * Desktop's sidebar liveness: `session.active_list` every few seconds while the app is in the foreground, and
     * at once when a turn starts or ends elsewhere. Stops in the background; the next foreground restarts it.
     */
    private fun startLiveSessions() {
        if (!appForeground || liveSessionsJob?.isActive == true) return
        val repo = repository ?: return
        liveSessionsJob = viewModelScope.launch {
            while (repository === repo && appForeground) {
                val snapshot = runCatching { repo.gateway.requestObject("session.active_list", JSONObject(), 15_000) }.getOrNull()
                if (snapshot != null) {
                    val viewing = uiState.activeChat?.storedSessionId?.takeIf { uiState.section == MainSection.CHAT }
                    val changed = liveSessions.apply(snapshot, viewing)
                    if (changed || (viewing != null && liveSessions.seen(viewing))) uiState = uiState.copy(sessionDots = liveSessions.dots())
                }
                kotlinx.coroutines.withTimeoutOrNull(LIVE_SESSIONS_POLL_MS) { liveSessionsPoke.receive() }
            }
        }
    }

    // ---- Approvals of turns the gateway owns (t_cde1eeab) ----------------------------------------------------
    private var gatewayApprovalsJob: Job? = null
    private val gatewayApprovalsPoke = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    /** Bots (connection:profile) whose plugin predates approval.pending: not asked again on this connection. */
    private val gatewayApprovalsUnsupported = mutableSetOf<String>()
    /** Gateway approvals answered on this phone whose answer is in flight or done: never shown again as waiting. */
    private val gatewayApprovalsAnswered = mutableSetOf<String>()

    /**
     * While the app is in front: asks the bot chat on screen (and every chat a listed approval still waits for in the
     * dialog or as a card) for approvals waiting in a turn the gateway owns, at once on [gatewayApprovalsPoke] (a chat
     * opens or resumes, the screen changes, the connection comes back) and every [GatewayApprovals.POLL_MS].
     */
    private fun startGatewayApprovals() {
        if (!appForeground || gatewayApprovalsJob?.isActive == true) return
        val repo = repository ?: return
        gatewayApprovalsJob = viewModelScope.launch {
            while (repository === repo && appForeground) {
                runCatching { pollGatewayApprovals() }.onFailure { if (it is CancellationException) throw it }
                kotlinx.coroutines.withTimeoutOrNull(com.nousresearch.hermesmobile.data.GatewayApprovals.POLL_MS) { gatewayApprovalsPoke.receive() }
            }
        }
    }

    /** Every gateway approval this phone shows now: cards, held, the dialog and its queue. */
    private fun shownGatewayApprovals(): List<ServerInteraction> =
        (approvalRouter.requests + listOfNotNull(uiState.interaction) + uiState.interactionQueue)
            .filter { com.nousresearch.hermesmobile.data.GatewayApprovals.isGateway(it) }.distinctBy { it.requestId }

    private suspend fun pollGatewayApprovals() {
        if (uiState.connectionState != GatewayConnectionState.CONNECTED) return
        val connection = uiState.activeConnectionId ?: return
        val epoch = connectionEpoch
        val chat = uiState.activeChat
        val onScreen = chat?.takeIf { chatViewOf(uiState, connectionEpoch).surface != null }
            ?.let { com.nousresearch.hermesmobile.data.GatewayApprovals.Watch(connection, it.profile, it.storedSessionId) }
        val watches = com.nousresearch.hermesmobile.data.GatewayApprovals.watches(onScreen, shownGatewayApprovals(), connection)
        if (watches.isEmpty()) return
        val app = getApplication<Application>()
        val accounts = withContext(Dispatchers.IO) { runCatching { com.nousresearch.hermesmobile.push.PushStore(app).accounts() }.getOrDefault(emptyList()) }
        for (watch in watches) {
            val account = accounts.firstOrNull { it.connection == watch.connection && it.profile == watch.profile && it.device.isNotEmpty() } ?: continue
            if (account.key in gatewayApprovalsUnsupported) continue
            val result = withContext(Dispatchers.IO) {
                runCatching { com.nousresearch.hermesmobile.push.PushClient.call(account, "approval.pending", JSONObject().put("session_id", watch.sessionId)) }
            }
            if (epoch != connectionEpoch || uiState.activeConnectionId != connection) return
            val listing = result.getOrElse { t ->
                if (t is CancellationException) throw t
                if (com.nousresearch.hermesmobile.data.GatewayApprovals.unsupported((t as? com.nousresearch.hermesmobile.push.PushRpcException)?.code)) {
                    gatewayApprovalsUnsupported += account.key
                }
                null
            } ?: continue
            applyGatewayApprovals(watch, com.nousresearch.hermesmobile.data.GatewayApprovals.parse(watch, listing))
        }
    }

    /** One chat's listing: new ones are routed like any approval (card in the chat on screen, else the dialog); gone ones leave. */
    private fun applyGatewayApprovals(watch: com.nousresearch.hermesmobile.data.GatewayApprovals.Watch, listed: List<ServerInteraction>) {
        val shown = shownGatewayApprovals()
        com.nousresearch.hermesmobile.data.GatewayApprovals.gone(watch, shown, listed).forEach { id ->
            completeInteraction(id)
            withdrawInlineApproval(id)
            gatewayApprovalsAnswered -= id
        }
        val known = shown.map { it.requestId }.toSet()
        // A twin the chat socket already delivered or settled is not shown again (t_72896471).
        com.nousresearch.hermesmobile.data.GatewayApprovals.notOnWire(listed, wireApprovalIds())
            .filter { it.requestId !in known && it.requestId !in gatewayApprovalsAnswered }.forEach(::routeApproval)
    }

    /** The answer to a gateway approval goes back through the plugin with its token, never on the chat socket. */
    private fun answerGatewayApproval(request: ServerInteraction, choice: String) {
        val watch = com.nousresearch.hermesmobile.data.GatewayApprovals.watchOf(request) ?: return
        val token = com.nousresearch.hermesmobile.data.GatewayApprovals.token(request)
        gatewayApprovalsAnswered += request.requestId
        val app = getApplication<Application>()
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val account = com.nousresearch.hermesmobile.push.PushStore(app).accounts()
                        .firstOrNull { it.connection == watch.connection && it.profile == watch.profile && it.device.isNotEmpty() }
                        ?: throw com.nousresearch.hermesmobile.push.PushRpcException("not_paired")
                    com.nousresearch.hermesmobile.push.PushClient.call(account, "approval.answer", JSONObject().put("token", token).put("choice", choice))
                }
            }
            outcome.onSuccess { result ->
                if (result.optString("status") == "already_resolved") uiState = uiState.copy(snackbar = string(R.string.gateway_approval_already))
            }.onFailure { t ->
                if (t is CancellationException) throw t
                val code = (t as? com.nousresearch.hermesmobile.push.PushRpcException)?.code ?: t.message
                // Still waiting? The next listing shows it again (with a fresh token), so nothing is answered by accident;
                // the card does not claim an answer that did not go in.
                gatewayApprovalsAnswered -= request.requestId
                val cards = uiState.approvalCards.filterNot { it.requestId == request.requestId && it.state != com.nousresearch.hermesmobile.data.ApprovalCards.State.PENDING }
                uiState = uiState.copy(approvalCards = cards, error = com.nousresearch.hermesmobile.data.GatewayApprovals.answerProblem(code))
                uiState.activeChat?.takeIf { it.storedSessionId == watch.sessionId }?.let { approvalStore.save(it.profile, it.storedSessionId, cards) }
                gatewayApprovalsPoke.trySend(Unit)
            }
        }
    }

    /** Opening a chat reads its finished turn, as in Desktop. */
    private fun markChatSeen(storedId: String) {
        if (liveSessions.seen(storedId)) uiState = uiState.copy(sessionDots = liveSessions.dots())
    }

    /** The page a chat was opened from (Bots, Home…): back from the chat returns there, not to the Chats list. */
    private var chatReturnSection: MainSection? = null

    private fun rememberChatOrigin() {
        chatReturnSection = when {
            uiState.section != MainSection.CHAT -> uiState.section
            uiState.activeChat != null -> chatReturnSection // one chat to another keeps the first one's origin
            else -> null
        }
    }

    fun closeActiveChat() {
        // A bot's one chat always closes back to the bots, even when a push or a restored page opened it.
        val back = chatReturnSection ?: uiState.activeChat
            ?.takeIf { com.nousresearch.hermesmobile.ui.screens.botChatProfile(it, uiState.profiles) != null }?.let { START_SECTION }
        handOffQueue()
        persistCurrentComposerNow()
        // Nothing on screen is a chat's draft any more: a late save cannot write it anywhere (Shomer t_478c28f5).
        composerKeeper.beginLoad()
        uiState.activeChat?.runtimeSessionId?.let(sessionModelPins::remove)
        navigate()
        resetStream()
        composerSaveJob?.cancel()
        uiState = uiState.copy(
            activeChat = null,
            tools = emptyList(),
            chatDraft = "",
            composerAttachments = emptyList(),
            queuedPrompts = emptyList(),
            reasoningText = "",
            liveStatuses = emptyList(),
            artifactSuggestions = emptyList(),
            sessionModelChoices = emptyList(),
            sessionUsage = null,
            loadingOlderMessages = false,
            slashCompletions = emptyList(),
            slashQuery = null,
            slashLoading = false,
            commandOutput = null,
            section = MainSection.CHAT
        )
        refreshSessions()
        if (back != null) switchSection(back, record = false)
    }

    /** The pages visited before this one, so system back returns to the previous page rather than to Home. */
    private val sectionHistory = ArrayDeque<MainSection>()
    val canNavigateBack: Boolean get() = sectionHistory.isNotEmpty() || uiState.section != START_SECTION

    /** System back: the previous page, or the bots (the start destination) once there is none. */
    fun navigateBack() {
        val previous = sectionHistory.removeLastOrNull() ?: START_SECTION.takeIf { uiState.section != START_SECTION } ?: return
        switchSection(previous, record = false)
    }

    fun switchSection(section: MainSection, record: Boolean = true) {
        // Kanban is a destination only while the gateway has it for the selected profile.
        if (section == MainSection.KANBAN && !uiState.kanbanAvailable) return switchSection(START_SECTION, record)
        if (record && section != uiState.section) {
            sectionHistory.remove(section)
            sectionHistory.addLast(uiState.section)
            while (sectionHistory.size > 20) sectionHistory.removeFirst()
        }
        chatReturnSection = null
        if (section != MainSection.BOTS) {
            // Hosted room work is gateway-owned and continues. Only retire the
            // mobile observer while its surface is not visible.
            groupPollingJob?.cancel()
            groupPollingJob = null
        }
        uiState = uiState.copy(section = section)
        when (section) {
            MainSection.BOTS -> {
                // No asset revision is exposed by profiles.get_asset. Re-entering
                // Bot Mode is therefore our explicit cross-device cache fence — at most every few minutes, since the
                // bots page is now the start page and every chat returns to it (clearing each time flashed initials).
                val now = System.currentTimeMillis()
                if (now - avatarCacheClearedAt > AVATAR_FENCE_MS) { clearAvatarCache(); avatarCacheClearedAt = now }
                // The roster is built from the profiles: rebuild it once they (and their latest messages) are in.
                refreshProfiles(then = ::refreshBotRoster)
                if (uiState.activeGroup != null) {
                    startGroupPolling(uiState.activeGroup!!.room.roomId, groupGeneration)
                } else {
                    refreshGroups()
                }
            }
            MainSection.CRON -> refreshCron()
            MainSection.KANBAN -> refreshKanban()
            MainSection.MESSAGING -> viewModelScope.launch { refreshMessagingAndPairing() }
            MainSection.CAPABILITIES, MainSection.PROVIDERS -> {
                val profile = uiState.capabilityProfile.takeIf { p -> uiState.profiles.any { it.name == p } }
                    ?: uiState.selectedProfile
                uiState = uiState.copy(capabilityProfile = profile)
                refreshCapabilities(profile)
            }
            MainSection.PROFILES -> refreshProfiles()
            // Home shows what is scheduled next.
            MainSection.HOME -> refreshCron()
            // Chats lists the scheduled jobs in its Routines section.
            MainSection.CHAT -> refreshCron()
            MainSection.SYSTEM, MainSection.MORE, MainSection.NOTIFICATIONS, MainSection.FILES, MainSection.MEMORY,
            MainSection.MODELS, MainSection.VOICE, MainSection.SERVER_SETTINGS, MainSection.GATEWAYS,
            MainSection.APPEARANCE, MainSection.ASSISTANT, MainSection.ABOUT -> Unit
        }
    }

    fun selectProfile(name: String) {
        if (name == uiState.selectedProfile) return
        telegramOnboardingPollingJob?.cancel()
        val updatedConfig = uiState.savedConfig?.copy(selectedProfile = name)
        if (updatedConfig != null) persistActiveConfig(updatedConfig, makeActive = true)
        // The Kanban board on screen belongs to the previous profile.
        uiState = uiState.copy(
            selectedProfile = name,
            telegramOnboarding = null,
            webhookReceipt = null,
            kanbanBoard = "",
            kanbanSnapshot = null,
            kanbanTaskId = null,
            kanbanTask = null
        )
        viewModelScope.launch {
            refreshMessagingAndPairing()
            refreshCronSupport(name)
        }
        refreshKanbanAvailability(name)
    }


    /**
     * Kanban shows only where the gateway has it active for the profile (`/api/dashboard/plugins`, which leaves out
     * hidden and disabled plugins) and its board routes answer. Re-run on connect and on every profile switch.
     */
    fun refreshKanbanAvailability(profile: String = uiState.selectedProfile) {
        val repo = repository ?: return
        val generation = ++kanbanAvailabilityGeneration
        viewModelScope.launch {
            val boards = runCatching {
                check(profile.isNotBlank() && profile != "all")
                check("kanban" in repo.rest.activeDashboardPlugins(profile)) { "Kanban is not active for this profile" }
                repo.rest.kanbanBoards(profile)
            }.getOrNull()
            if (generation != kanbanAvailabilityGeneration || repository !== repo) return@launch
            val available = boards != null
            val knownSlugs = boards?.boards.orEmpty().map { it.slug }
            uiState = uiState.copy(
                kanbanAvailable = available,
                kanbanBoards = boards,
                kanbanBoard = uiState.kanbanBoard.takeIf { it in knownSlugs }.orEmpty(),
                kanbanSnapshot = null,
                kanbanTaskId = null,
                kanbanTask = null
            )
            if (!available && uiState.section == MainSection.KANBAN) switchSection(START_SECTION, record = false)
            // A board on screen is loaded for the profile that is now selected.
            if (available && uiState.section == MainSection.KANBAN) refreshKanban()
        }
    }

    /** Loads the board on screen (the selected one, else the server's current board). */
    fun refreshKanban(board: String = uiState.kanbanBoard) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        val generation = ++kanbanBoardGeneration
        viewModelScope.launch {
            uiState = uiState.copy(kanbanLoading = true, kanbanError = null)
            runCatching {
                val boards = repo.rest.kanbanBoards(profile)
                val slug = board.takeIf { wanted -> boards.boards.any { it.slug == wanted } }
                    ?: boards.current.ifBlank { boards.boards.firstOrNull()?.slug.orEmpty() }
                val snapshot = if (slug.isBlank()) KanbanBoardSnapshot(emptyList()) else repo.rest.kanbanBoard(profile, slug)
                Triple(boards, slug, snapshot)
            }.onSuccess { (boards, slug, snapshot) ->
                if (generation != kanbanBoardGeneration || repository !== repo || uiState.selectedProfile != profile) return@onSuccess
                uiState = uiState.copy(
                    kanbanBoards = boards,
                    kanbanBoard = slug,
                    kanbanSnapshot = snapshot,
                    kanbanLoading = false
                )
            }.onFailure {
                if (generation == kanbanBoardGeneration) uiState = uiState.copy(kanbanLoading = false, kanbanError = it.message)
            }
        }
    }

    fun selectKanbanBoard(slug: String) {
        if (slug == uiState.kanbanBoard) return
        uiState = uiState.copy(kanbanTaskId = null, kanbanTask = null)
        refreshKanban(slug)
    }

    fun openKanbanTask(taskId: String) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        val board = uiState.kanbanBoard
        uiState = uiState.copy(kanbanTaskId = taskId, kanbanTask = null)
        viewModelScope.launch {
            runCatching { repo.rest.kanbanTask(profile, board, taskId) }
                .onSuccess { detail ->
                    if (uiState.kanbanTaskId == taskId && uiState.kanbanBoard == board) uiState = uiState.copy(kanbanTask = detail)
                }
                .onFailure {
                    if (uiState.kanbanTaskId == taskId) uiState = uiState.copy(kanbanTaskId = null, snackbar = it.message)
                }
        }
    }

    fun closeKanbanTask() {
        uiState = uiState.copy(kanbanTaskId = null, kanbanTask = null)
    }

    /** Desktop's unblock: a blocked card goes back to Ready. */
    fun unblockKanbanTask(taskId: String) = kanbanTaskAction(taskId, R.string.kanban_unblocked_message) { repo, profile, board ->
        repo.rest.kanbanUnblock(profile, board, taskId)
    }

    /** Releases a running worker's claim: the card returns to the queue. */
    fun releaseKanbanTask(taskId: String) = kanbanTaskAction(taskId, R.string.kanban_released_message) { repo, profile, board ->
        repo.rest.kanbanReclaim(profile, board, taskId)
    }

    /** Desktop's move: the card lands in [status] at once and goes back to its old column if the server refuses. */
    fun moveKanbanTask(taskId: String, status: String) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        val board = uiState.kanbanBoard
        val previous = uiState.kanbanSnapshot
        if (previous != null) uiState = uiState.copy(kanbanSnapshot = previous.moveTask(taskId, status))
        viewModelScope.launch {
            runCatching { repo.rest.kanbanMoveTask(profile, board, taskId, status) }
                .onFailure {
                    if (uiState.kanbanBoard == board) uiState = uiState.copy(kanbanSnapshot = previous, snackbar = it.message)
                }
            refreshKanban(board)
            if (uiState.kanbanTaskId == taskId) openKanbanTask(taskId)
        }
    }

    private fun kanbanTaskAction(
        taskId: String,
        doneMessage: Int,
        call: suspend (HermesRepository, String, String) -> JSONObject
    ) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        val board = uiState.kanbanBoard
        viewModelScope.launch {
            uiState = uiState.copy(kanbanBusy = true)
            runCatching { call(repo, profile, board) }
                .onSuccess {
                    uiState = uiState.copy(kanbanBusy = false, snackbar = string(doneMessage))
                    refreshKanban(board)
                    if (uiState.kanbanTaskId == taskId) openKanbanTask(taskId)
                }
                .onFailure { uiState = uiState.copy(kanbanBusy = false, snackbar = it.message) }
        }
    }

    fun selectCapabilityProfile(name: String) {
        if (name == uiState.capabilityProfile) return
        capabilitiesGeneration += 1
        capabilityOAuthJob?.cancel()
        uiState = uiState.copy(
            capabilityProfile = name,
            capabilities = null,
            capabilitySkillSearchResults = emptyList(),
            capabilitySkillDetail = null,
            capabilityToolsetConfig = null,
            capabilityOAuthFlow = null,
            pendingCapabilityModelChange = null
        )
        refreshCapabilities(name)
    }

    fun refreshCapabilities(profile: String = uiState.capabilityProfile) {
        val repo = repository ?: return
        val connection = connectionGeneration
        val generation = ++capabilitiesGeneration
        viewModelScope.launch {
            uiState = uiState.copy(capabilitiesLoading = true, error = null)
            val snapshot = runCatching { loadCapabilitiesSnapshot(repo, profile) }
            if (connection != connectionGeneration || generation != capabilitiesGeneration || repository !== repo) return@launch
            snapshot.onSuccess {
                uiState = uiState.copy(capabilities = it, capabilitiesLoading = false)
            }.onFailure {
                uiState = uiState.copy(capabilitiesLoading = false, error = it.message ?: "Could not load Hermes capabilities")
            }
        }
    }

    private suspend fun loadCapabilitiesSnapshot(repo: HermesRepository, profile: String): CapabilitySnapshot = coroutineScope {
        val modelInfo = async { runCatching { repo.rest.capabilityModelInfo(profile) } }
        val models = async { runCatching { repo.rest.capabilityModelOptions(profile) } }
        val skills = async { runCatching { repo.rest.capabilitySkills(profile) } }
        val official = async { runCatching { repo.rest.capabilityOfficialSkills(profile) } }
        val toolsets = async { runCatching { repo.rest.capabilityToolsets(profile) } }
        val mcp = async { runCatching { repo.rest.capabilityMcpServers(profile) } }
        val mcpCatalog = async { runCatching { repo.rest.capabilityMcpCatalog(profile) } }
        val env = async { runCatching { repo.rest.capabilityEnvVars(profile) } }
        val endpoints = async { runCatching { repo.rest.capabilityCustomEndpoints(profile) } }
        val oauth = async { runCatching { repo.rest.capabilityOAuthProviders(profile) } }

        val modelInfoR = modelInfo.await()
        val modelsR = models.await()
        val skillsR = skills.await()
        val officialR = official.await()
        val toolsetsR = toolsets.await()
        val mcpR = mcp.await()
        val mcpCatalogR = mcpCatalog.await()
        val envR = env.await()
        val endpointsR = endpoints.await()
        val oauthR = oauth.await()
        val unsupported = buildSet {
            if (modelInfoR.isFailure || modelsR.isFailure) add("models")
            if (skillsR.isFailure) add("skills")
            if (officialR.isFailure) add("skills-hub")
            if (toolsetsR.isFailure) add("toolsets")
            if (mcpR.isFailure) add("mcp")
            if (mcpCatalogR.isFailure) add("mcp-catalog")
            if (envR.isFailure) add("credentials")
            if (endpointsR.isFailure) add("custom-endpoints")
            if (oauthR.isFailure) add("oauth")
        }
        CapabilitySnapshot(
            profile = profile,
            modelInfo = modelInfoR.getOrDefault(CapabilityModelInfo()),
            modelProviders = modelsR.getOrDefault(emptyList()),
            skills = skillsR.getOrDefault(emptyList()),
            officialSkills = officialR.getOrDefault(emptyList()),
            toolsets = toolsetsR.getOrDefault(emptyList()),
            mcpServers = mcpR.getOrDefault(emptyList()),
            mcpCatalog = mcpCatalogR.getOrDefault(emptyList()),
            envVars = envR.getOrDefault(emptyList()),
            customEndpoints = endpointsR.getOrDefault(emptyList()),
            oauthProviders = oauthR.getOrDefault(emptyList()),
            unsupported = unsupported
        )
    }

    private fun capabilityMutation(
        key: String,
        success: String,
        refresh: Boolean = true,
        action: suspend (HermesRepository, String) -> Unit
    ) {
        val repo = repository ?: return
        val profile = uiState.capabilityProfile
        val connection = connectionGeneration
        val generation = capabilitiesGeneration
        viewModelScope.launch {
            uiState = uiState.copy(capabilityActionBusy = key, error = null)
            runCatching { action(repo, profile) }
                .onSuccess {
                    if (connection != connectionGeneration || generation != capabilitiesGeneration || repository !== repo || uiState.capabilityProfile != profile) return@onSuccess
                    uiState = uiState.copy(capabilityActionBusy = null, snackbar = success)
                    if (refresh) refreshCapabilities(profile)
                }
                .onFailure {
                    if (connection == connectionGeneration && generation == capabilitiesGeneration && repository === repo && uiState.capabilityProfile == profile) {
                        uiState = uiState.copy(capabilityActionBusy = null, error = it.message)
                    }
                }
        }
    }

    fun setCapabilityModel(provider: String, model: String) {
        if (provider.isBlank() || model.isBlank()) return
        val repo = repository ?: return
        val profile = uiState.capabilityProfile
        val connection = connectionGeneration
        val generation = capabilitiesGeneration
        viewModelScope.launch {
            uiState = uiState.copy(capabilityActionBusy = "model", error = null)
            runCatching { repo.rest.setCapabilityModel(profile, provider, model) }
                .onSuccess { result ->
                    if (connection != connectionGeneration || generation != capabilitiesGeneration || repository !== repo || uiState.capabilityProfile != profile) return@onSuccess
                    if (result.optBoolean("confirm_required", false)) {
                        uiState = uiState.copy(
                            capabilityActionBusy = null,
                            pendingCapabilityModelChange = PendingCapabilityModelChange(
                                profile = profile,
                                provider = provider,
                                model = model,
                                message = result.optString("confirm_message").ifBlank { "Hermes requires confirmation before switching to this model." }
                            )
                        )
                    } else {
                        uiState = uiState.copy(capabilityActionBusy = null, snackbar = string(R.string.i18n_vm_model_updated))
                        refreshCapabilities(profile)
                    }
                }
                .onFailure { error ->
                    if (connection == connectionGeneration && generation == capabilitiesGeneration && repository === repo && uiState.capabilityProfile == profile) {
                        uiState = uiState.copy(capabilityActionBusy = null, error = error.message)
                    }
                }
        }
    }

    fun confirmCapabilityModelChange() {
        val pending = uiState.pendingCapabilityModelChange ?: return
        if (pending.profile != uiState.capabilityProfile) {
            uiState = uiState.copy(pendingCapabilityModelChange = null)
            return
        }
        capabilityMutation("model-confirm", string(R.string.i18n_vm_model_updated)) { repo, profile ->
            val result = repo.rest.setCapabilityModel(profile, pending.provider, pending.model, confirmExpensive = true)
            if (!result.optBoolean("ok", true)) error(result.optString("confirm_message").ifBlank { "Hermes rejected the model change" })
            uiState = uiState.copy(pendingCapabilityModelChange = null)
        }
    }

    fun cancelCapabilityModelChange() { uiState = uiState.copy(pendingCapabilityModelChange = null) }

    fun setCapabilitySkillEnabled(skill: CapabilitySkill, enabled: Boolean) =
        capabilityMutation("skill:${skill.name}", if (enabled) "Skill enabled" else "Skill disabled") { repo, profile ->
            repo.rest.setCapabilitySkillEnabled(profile, skill.name, enabled)
        }

    fun openCapabilitySkill(skill: CapabilitySkill) {
        val repo = repository ?: return
        val profile = uiState.capabilityProfile
        val connection = connectionGeneration
        val generation = capabilitiesGeneration
        viewModelScope.launch {
            uiState = uiState.copy(capabilityActionBusy = "skill-detail:${skill.name}", error = null)
            runCatching { repo.rest.capabilitySkillContent(profile, skill.name) }
                .onSuccess { result ->
                    if (connection != connectionGeneration || generation != capabilitiesGeneration || repository !== repo || uiState.capabilityProfile != profile) return@onSuccess
                    uiState = uiState.copy(
                        capabilitySkillDetail = CapabilitySkillDocument(
                            name = result.optString("name").ifBlank { skill.name },
                            content = result.optString("content"),
                            path = result.optString("path")
                        ),
                        capabilityActionBusy = null
                    )
                }
                .onFailure { error ->
                    if (connection == connectionGeneration && generation == capabilitiesGeneration && repository === repo && uiState.capabilityProfile == profile) {
                        uiState = uiState.copy(capabilityActionBusy = null, error = error.message)
                    }
                }
        }
    }

    fun closeCapabilitySkill() { uiState = uiState.copy(capabilitySkillDetail = null) }

    fun searchCapabilitySkills(query: String) {
        val repo = repository ?: return
        val profile = uiState.capabilityProfile
        val generation = capabilitiesGeneration
        if (query.isBlank()) {
            uiState = uiState.copy(capabilitySkillSearchResults = emptyList())
            return
        }
        viewModelScope.launch {
            runCatching { repo.rest.searchCapabilitySkills(profile, query) }
                .onSuccess {
                    if (repository === repo && generation == capabilitiesGeneration) {
                        uiState = uiState.copy(capabilitySkillSearchResults = it)
                    }
                }
                .onFailure { if (repository === repo && generation == capabilitiesGeneration) uiState = uiState.copy(error = it.message) }
        }
    }

    fun installCapabilitySkill(skill: CapabilitySkill) =
        capabilityMutation("skill-install:${skill.identifier}", "Skill installation started") { repo, profile ->
            repo.rest.installCapabilitySkill(profile, skill.identifier.ifBlank { skill.name })
        }

    fun uninstallCapabilitySkill(skill: CapabilitySkill) =
        capabilityMutation("skill-uninstall:${skill.name}", "Skill uninstall started") { repo, profile ->
            repo.rest.uninstallCapabilitySkill(profile, skill.name)
        }

    fun updateCapabilitySkills() =
        capabilityMutation("skills-update", "Skill update started") { repo, profile ->
            repo.rest.updateCapabilitySkills(profile)
        }

    fun setCapabilityToolsetEnabled(toolset: CapabilityToolset, enabled: Boolean) =
        capabilityMutation("toolset:${toolset.name}", if (enabled) "Toolset enabled" else "Toolset disabled") { repo, profile ->
            repo.rest.setCapabilityToolsetEnabled(profile, toolset.name, enabled)
        }

    fun loadCapabilityToolsetConfig(toolset: CapabilityToolset) {
        val repo = repository ?: return
        val profile = uiState.capabilityProfile
        val generation = capabilitiesGeneration
        viewModelScope.launch {
            uiState = uiState.copy(capabilityActionBusy = "toolset-config:${toolset.name}")
            runCatching { repo.rest.capabilityToolsetConfig(profile, toolset.name) }
                .onSuccess {
                    if (repository === repo && generation == capabilitiesGeneration) {
                        uiState = uiState.copy(capabilityToolsetConfig = it, capabilityActionBusy = null)
                    }
                }.onFailure {
                    if (repository === repo && generation == capabilitiesGeneration) {
                        uiState = uiState.copy(capabilityActionBusy = null, error = it.message)
                    }
                }
        }
    }

    fun closeCapabilityToolsetConfig() { uiState = uiState.copy(capabilityToolsetConfig = null) }

    fun selectCapabilityToolsetProvider(toolset: String, provider: String) =
        capabilityMutation("toolset-provider:$toolset", "Tool provider updated") { repo, profile ->
            repo.rest.selectCapabilityToolsetProvider(profile, toolset, provider)
        }

    fun saveCapabilityToolsetEnv(toolset: String, env: Map<String, String>) =
        capabilityMutation("toolset-env:$toolset", "Tool credentials saved") { repo, profile ->
            repo.rest.saveCapabilityToolsetEnv(profile, toolset, env.filterValues(String::isNotBlank))
        }

    fun addCapabilityMcpServer(name: String, url: String, command: String, args: List<String>) {
        if (name.isBlank() || (url.isBlank() && command.isBlank())) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_mcp_needs))
            return
        }
        capabilityMutation("mcp-add", "MCP server added") { repo, profile ->
            repo.rest.addCapabilityMcpServer(profile, name.trim(), url.trim(), command.trim(), args.filter(String::isNotBlank))
        }
    }

    fun removeCapabilityMcpServer(server: CapabilityMcpServer) =
        capabilityMutation("mcp-remove:${server.name}", "MCP server removed") { repo, profile ->
            repo.rest.removeCapabilityMcpServer(profile, server.name)
        }

    fun setCapabilityMcpEnabled(server: CapabilityMcpServer, enabled: Boolean) =
        capabilityMutation("mcp:${server.name}", if (enabled) "MCP enabled" else "MCP disabled") { repo, profile ->
            repo.rest.setCapabilityMcpServerEnabled(profile, server.name, enabled)
        }

    fun testCapabilityMcp(server: CapabilityMcpServer) {
        val repo = repository ?: return
        val profile = uiState.capabilityProfile
        capabilityMutation("mcp-test:${server.name}", "MCP test completed", refresh = false) { _, _ ->
            val result = repo.rest.testCapabilityMcpServer(profile, server.name)
            if (!result.optBoolean("ok", false)) error(result.optString("error").ifBlank { "MCP test failed" })
            val count = (result.optJSONArray("tools") ?: org.json.JSONArray()).length()
            uiState = uiState.copy(snackbar = string(R.string.i18n_vm_mcp_tools, server.name, count))
        }
    }

    fun installCapabilityMcpCatalog(entry: CapabilityMcpCatalogEntry, env: Map<String, String>) =
        capabilityMutation("mcp-install:${entry.name}", "MCP installation started") { repo, profile ->
            repo.rest.installCapabilityMcpCatalog(profile, entry.name, env.filterValues(String::isNotBlank))
        }

    fun setCapabilityEnvVar(variable: CapabilityEnvVar, value: String) {
        if (value.isBlank()) return
        capabilityMutation("env:${variable.key}", "Credential saved") { repo, profile ->
            repo.rest.setCapabilityEnvVar(profile, variable.key, value, providerSetup = variable.provider.isNotBlank())
        }
    }

    fun deleteCapabilityEnvVar(variable: CapabilityEnvVar) =
        capabilityMutation("env-delete:${variable.key}", "Credential removed") { repo, profile ->
            repo.rest.deleteCapabilityEnvVar(profile, variable.key)
        }

    fun saveCapabilityCustomEndpoint(
        existingId: String?, name: String, baseUrl: String, model: String, apiKey: String, apiMode: String, makeDefault: Boolean
    ) {
        if (name.isBlank() || baseUrl.isBlank() || model.isBlank()) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_endpoint_needs))
            return
        }
        capabilityMutation("custom-endpoint", "Custom endpoint saved") { repo, profile ->
            val resolved = if (existingId != null && apiKey.isBlank()) {
                // The read contract exposes only a key preview. Do not force the user to re-enter
                // a stored secret just to edit name/model/transport; POST omits blank api_key and
                // the gateway preserves the existing credential.
                baseUrl
            } else {
                val check = repo.rest.validateCapabilityCustomEndpoint(profile, name, baseUrl, model, apiKey, apiMode)
                if (!check.optBoolean("ok", false)) error(check.optString("message").ifBlank { "Custom endpoint validation failed" })
                check.optString("resolved_base_url").ifBlank { baseUrl }
            }
            repo.rest.saveCapabilityCustomEndpoint(profile, existingId, name, resolved, model, apiKey, apiMode, makeDefault = makeDefault)
        }
    }

    fun activateCapabilityCustomEndpoint(endpoint: CapabilityCustomEndpoint) =
        capabilityMutation("custom-activate:${endpoint.id}", "Custom endpoint activated") { repo, profile ->
            repo.rest.activateCapabilityCustomEndpoint(profile, endpoint.id)
        }

    fun deleteCapabilityCustomEndpoint(endpoint: CapabilityCustomEndpoint) =
        capabilityMutation("custom-delete:${endpoint.id}", "Custom endpoint removed") { repo, profile ->
            repo.rest.deleteCapabilityCustomEndpoint(profile, endpoint.id)
        }

    fun startCapabilityOAuth(provider: CapabilityOAuthProvider) {
        if (provider.flow == "device_code") {
            uiState = uiState.copy(
                error = string(R.string.i18n_vm_device_code)
            )
            return
        }
        if (provider.flow == "external") {
            uiState = uiState.copy(error = string(R.string.i18n_vm_external_auth, provider.name))
            return
        }
        val repo = repository ?: return
        val profile = uiState.capabilityProfile
        val generation = capabilitiesGeneration
        capabilityOAuthJob?.cancel()
        capabilityOAuthJob = viewModelScope.launch {
            uiState = uiState.copy(capabilityActionBusy = "oauth:${provider.id}", error = null)
            runCatching { repo.rest.startCapabilityOAuth(profile, provider.id) }
                .onSuccess { flow ->
                    if (repository !== repo || generation != capabilitiesGeneration) return@onSuccess
                    uiState = uiState.copy(capabilityOAuthFlow = flow, capabilityActionBusy = null)
                    val url = flow.authUrl.ifBlank { flow.verificationUrl }
                    if (url.isNotBlank()) {
                        runCatching {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            getApplication<Application>().startActivity(intent)
                        }.onFailure { uiState = uiState.copy(error = string(R.string.i18n_vm_oauth_open_failed, it.message.orEmpty())) }
                    }
                }
                .onFailure {
                    if (repository === repo && generation == capabilitiesGeneration) {
                        uiState = uiState.copy(capabilityActionBusy = null, error = it.message)
                    }
                }
        }
    }

    fun submitCapabilityOAuthCode(code: String) {
        val flow = uiState.capabilityOAuthFlow ?: return
        if (code.isBlank()) return
        val repo = repository ?: return
        val profile = uiState.capabilityProfile
        capabilityMutation("oauth-submit:${flow.providerId}", "Provider connected", refresh = false) { _, _ ->
            val result = repo.rest.submitCapabilityOAuthCode(profile, flow, code.trim())
            if (!result.optBoolean("ok", false) && result.optString("status") != "approved") {
                error(result.optString("error").ifBlank { "Provider sign-in was not approved" })
            }
            uiState = uiState.copy(capabilityOAuthFlow = null)
            refreshCapabilities(profile)
        }
    }

    fun dismissCapabilityOAuth() { uiState = uiState.copy(capabilityOAuthFlow = null) }

    fun disconnectCapabilityOAuth(provider: CapabilityOAuthProvider) =
        capabilityMutation("oauth-disconnect:${provider.id}", "Provider disconnected") { repo, profile ->
            repo.rest.disconnectCapabilityOAuth(profile, provider.id)
        }

    fun selectSessionFilter(name: String) {
        uiState = uiState.copy(sessionProfileFilter = name)
        if (uiState.sessionSearchQuery.isNotBlank()) searchSessions(uiState.sessionSearchQuery)
    }

    var incomingShare by mutableStateOf<IncomingShare?>(null)
        private set
    var importingShare by mutableStateOf(false)
        private set
    fun receiveShare(intent: Intent?) {
        if (intent?.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        if (importingShare || incomingShare != null) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_share_pending))
            return
        }
        importingShare = true
        viewModelScope.launch {
            try {
                incomingShare = ShareImport.read(getApplication(), requireNotNull(intent))
                uiState = uiState.copy(section = MainSection.CHAT)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { uiState = uiState.copy(error = e.message) }
            finally { importingShare = false }
        }
    }
    fun discardIncomingShare() {
        val pending = incomingShare ?: return
        incomingShare = null
        viewModelScope.launch(Dispatchers.IO) { ShareImport.discard(getApplication(), pending) }
    }
    fun acceptIncomingShare() {
        val pending = incomingShare ?: return
        // A read-only transcript takes no drafts: the share stays pending for another chat.
        if (uiState.activeChat == null || readOnlyActiveChat()) return
        if (uiState.composerAttachments.size + pending.files.size > MAX_COMPOSER_ATTACHMENTS) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_six_files))
            return
        }
        uiState = uiState.copy(section = MainSection.CHAT,
            chatDraft = listOf(uiState.chatDraft, pending.text).filter { it.isNotBlank() }.joinToString("\n\n"),
            composerAttachments = uiState.composerAttachments + pending.files)
        incomingShare = null
        persistComposerSoon(immediate = true)
    }

    fun setChatDraft(value: String) = setChatDraft(value, typed = true)

    /**
     * Desktop's edit: the message returns to the composer, and sending it rewinds the chat to that turn and
     * runs it again instead of adding a new message at the end.
     */
    fun startEdit(message: ChatMessage) {
        if (readOnlyActiveChat()) return
        val chat = uiState.activeChat ?: return
        val index = chat.messages.indexOfFirst { it.stableKey == message.stableKey }
        if (index < 0 || message.role != "user") return
        fun visibleUser(m: ChatMessage) = m.role == "user" && m.renderable
        chat.messages.subList(0, index).count(::visibleUser).let { ordinal ->
            uiState = uiState.copy(activeChat = chat.copy(editing = EditingTurn(
                key = message.stableKey,
                rowId = message.rowId,
                ordinal = ordinal,
                laterTurns = chat.messages.drop(index + 1).count(::visibleUser)
            )))
        }
        // Whole, however long: an edit is not a paste.
        setChatDraft(message.editText, typed = false)
    }

    fun cancelEdit() {
        val chat = uiState.activeChat ?: return
        uiState = uiState.copy(activeChat = chat.copy(editing = null), chatDraft = "")
        persistComposerSoon(immediate = true)
    }

    /** Answers the "remove what follows?" question an edit of an older turn asks. */
    fun confirmEdit(confirmed: Boolean) {
        val chat = uiState.activeChat ?: return
        val editing = chat.editing ?: return
        uiState = uiState.copy(activeChat = chat.copy(editing = editing.copy(confirming = false)))
        if (confirmed) sendMessage(uiState.chatDraft, deepConfirmed = true)
    }

    private fun setChatDraft(value: String, typed: Boolean) {
        if (uiState.activeChat == null) return
        if (typed && pasteToAttachment(uiState.chatDraft, value)) return
        uiState = uiState.copy(chatDraft = value)
        persistComposerSoon()
        requestSlashCompletions(value)
    }

    private fun string(id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    /**
     * Desktop-style `/` palette. The command itself is matched locally against `commands.catalog`
     * (loaded once per session), so the list appears on `/` and narrows instantly per keystroke;
     * arguments (`/personality al`) and gateways without the catalog use debounced `complete.slash`.
     */
    private fun requestSlashCompletions(draft: String) {
        slashCompletionJob?.cancel()
        val query = SlashCommands.query(draft)
        val repo = repository
        val chat = uiState.activeChat
        if (query == null || repo == null || chat == null) {
            if (uiState.slashQuery != null || uiState.slashCompletions.isNotEmpty()) {
                uiState = uiState.copy(slashCompletions = emptyList(), slashQuery = null, slashLoading = false)
            }
            return
        }
        val catalog = slashCatalog?.takeIf { it.first == chat.runtimeSessionId }?.second
        if (SlashCommands.commandStage(query) && catalog?.entries?.isNotEmpty() == true) {
            uiState = uiState.copy(slashCompletions = SlashCommands.filter(catalog, query), slashReplaceFrom = 1, slashQuery = query, slashLoading = false)
            return
        }
        if (SlashCommands.commandStage(query) && catalog == null) {
            uiState = uiState.copy(slashQuery = query, slashLoading = true)
            if (slashCatalogJob?.isActive == true) return
            slashCatalogJob = viewModelScope.launch {
                val loaded = runCatching { repo.commandsCatalog(chat.runtimeSessionId, chat.profile) }
                    .getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else SlashCatalog(emptyList()) }
                if (repository !== repo || uiState.activeChat?.runtimeSessionId != chat.runtimeSessionId) return@launch
                slashCatalog = chat.runtimeSessionId to loaded
                uiState = uiState.copy(slashLoading = false)
                requestSlashCompletions(uiState.chatDraft)
            }
            return
        }
        // Command-stage rows would apply to the wrong span once the draft is in its arguments.
        val stale = uiState.slashQuery?.let(SlashCommands::commandStage) != false
        uiState = uiState.copy(slashQuery = query, slashCompletions = if (stale) emptyList() else uiState.slashCompletions)
        slashCompletionJob = viewModelScope.launch {
            delay(140)
            runCatching { repo.completeSlash(chat.runtimeSessionId, chat.profile, query) }
                .onSuccess { (items, replaceFrom) ->
                    if (uiState.chatDraft == draft && uiState.activeChat?.runtimeSessionId == chat.runtimeSessionId) {
                        uiState = uiState.copy(slashCompletions = items, slashReplaceFrom = replaceFrom, slashLoading = false)
                    }
                }
                .onFailure { if (it !is kotlinx.coroutines.CancellationException) uiState = uiState.copy(slashCompletions = emptyList(), slashLoading = false) }
        }
    }

    fun applySlashCompletion(item: SlashCompletion) {
        setChatDraft(SlashCommands.apply(uiState.chatDraft, item, uiState.slashReplaceFrom))
    }

    fun dismissCommandOutput() {
        uiState = uiState.copy(commandOutput = null)
    }

    fun addComposerAttachments(uris: List<Uri>) {
        if (readOnlyActiveChat()) return
        val chat = uiState.activeChat ?: return
        val resolver = getApplication<Application>().contentResolver
        val existing = uiState.composerAttachments
        val room = (MAX_COMPOSER_ATTACHMENTS - existing.size).coerceAtLeast(0)
        if (room == 0) {
            uiState = uiState.copy(snackbar = string(R.string.i18n_vm_max_attachments, MAX_COMPOSER_ATTACHMENTS))
            return
        }
        val added = uris.take(room).mapNotNull { uri ->
            runCatching {
                runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                var name = uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
                var size = 0L
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = cursor.getString(it) ?: name }
                        cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = cursor.getLong(it) }
                    }
                }
                if (size > MAX_ATTACHMENT_BYTES) {
                    throw IllegalArgumentException("$name is larger than 25 MB")
                }
                ComposerAttachment(
                    id = UUID.randomUUID().toString(),
                    uri = uri.toString(),
                    name = name,
                    mimeType = resolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" },
                    size = size
                )
            }.onFailure { uiState = uiState.copy(error = it.message) }.getOrNull()
        }.filterNot { candidate -> existing.any { it.uri == candidate.uri } }
        if (uiState.activeChat?.runtimeSessionId != chat.runtimeSessionId) return
        uiState = uiState.copy(composerAttachments = (existing + added).take(MAX_COMPOSER_ATTACHMENTS))
        persistComposerSoon(immediate = true)
    }

    /**
     * Desktop's large-paste policy: one insertion over [LARGE_PASTE_CHARS] becomes a `.txt` attachment instead of
     * flooding the composer. Returns true when it took the paste.
     */
    private fun pasteToAttachment(before: String, after: String): Boolean {
        val prefix = before.commonPrefixWith(after).length
        val suffix = before.substring(prefix).commonSuffixWith(after.substring(prefix)).length
        val inserted = after.substring(prefix, after.length - suffix)
        if (inserted.length <= LARGE_PASTE_CHARS || before.length - prefix - suffix > 0) return false
        if (uiState.composerAttachments.size >= MAX_COMPOSER_ATTACHMENTS) return false
        val dir = java.io.File(getApplication<Application>().filesDir, "composer-pastes").apply { mkdirs() }
        // Pastes live until sent; drop the ones left behind by drafts abandoned a week ago (never one the outbox or a
        // saved draft holds, and none at all while the outbox cannot say for sure which it holds).
        com.nousresearch.hermesmobile.data.Outboxes.filesToKeep(getApplication())?.let { outboxFiles ->
            val held = outboxFiles + runCatching { composerStore.referencedAttachmentUris() }.getOrElse { return@let }
            dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 7L * 24 * 3600 * 1000 && Uri.fromFile(it).toString() !in held }?.forEach { it.delete() }
        }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
        val file = java.io.File(dir, "pasted_content_${stamp}_${UUID.randomUUID().toString().take(6)}.txt")
        runCatching { file.writeText(inserted) }.onFailure { return false }
        uiState = uiState.copy(
            chatDraft = after.substring(0, prefix) + after.substring(after.length - suffix),
            composerAttachments = uiState.composerAttachments + ComposerAttachment(
                id = UUID.randomUUID().toString(),
                uri = Uri.fromFile(file).toString(),
                name = file.name,
                mimeType = "text/plain",
                size = file.length()
            )
        )
        persistComposerSoon(immediate = true)
        return true
    }

    fun removeComposerAttachment(id: String) {
        uiState = uiState.copy(composerAttachments = uiState.composerAttachments.filterNot { it.id == id })
        persistComposerSoon(immediate = true)
    }

    /** The outbox key of the writable chat on screen (null: none). */
    private fun activeOutboxKey(): String? = uiState.activeChat?.takeUnless { it.readOnly }?.let(::composerKey)

    /** The open chat's queue lane, from the outbox (never from the composer): on every change of either. */
    private fun refreshOutboxView() {
        val view = activeOutboxKey()?.let(outbox::view).orEmpty()
        if (view != uiState.queuedPrompts) uiState = uiState.copy(queuedPrompts = view)
    }

    /** You removed a waiting message (never one going out). What waited behind it may go now. */
    fun removeQueuedPrompt(id: String) {
        afterQueueChange(outbox.discard(id), R.string.queue_clear_failed)
    }

    /**
     * You edited a waiting message. Saving an edit of a held one (not sent, not sure it sent, an edit not applied) is
     * the choice to send it again: it goes first, then what waited behind it.
     */
    fun updateQueuedPrompt(id: String, text: String): Boolean {
        val result = outbox.update(id, text)
        afterQueueChange(result, R.string.queue_change_failed)
        return result != com.nousresearch.hermesmobile.data.OutboxChange.NOT_SAVED
    }

    /** Send again: a held message (not sent, not sure it sent) waits for its turn again, at its place. */
    fun retryQueuedPrompt(id: String) {
        afterQueueChange(outbox.retry(id), R.string.queue_change_failed)
    }

    /**
     * What a change you made to the queue did: done, the chat drains; the disk refused it, nothing changed (the entry
     * is still there, as it was) and the chat says so (Tzvi 2026-11-15: a failed write stops and says so).
     */
    private fun afterQueueChange(result: com.nousresearch.hermesmobile.data.OutboxChange, failed: Int) {
        when (result) {
            com.nousresearch.hermesmobile.data.OutboxChange.DONE -> drainIdleChatSoon()
            com.nousresearch.hermesmobile.data.OutboxChange.NOT_SAVED -> uiState = uiState.copy(error = string(failed))
            com.nousresearch.hermesmobile.data.OutboxChange.NOT_ALLOWED -> Unit
        }
    }

    /** The chat on screen is idle and its outbox may go on: drain it. */
    private fun drainIdleChatSoon() {
        uiState.activeChat?.takeIf { !it.running }?.let { drainQueuedPromptSoon(it.runtimeSessionId) }
    }

    fun moveQueuedPrompt(id: String, delta: Int) {
        // You may have moved something ahead of a held message: that may go now.
        afterQueueChange(outbox.move(id, delta), R.string.queue_change_failed)
    }

    /** Clear: off the disk first, all together, then off the screen; if the disk refuses, all stay and it says so. */
    fun clearQueuedPrompts() {
        val key = activeOutboxKey() ?: return
        if (outbox.discardAll(key) == com.nousresearch.hermesmobile.data.OutboxChange.NOT_SAVED) {
            uiState = uiState.copy(error = string(R.string.queue_clear_failed))
        }
    }

    fun refreshSessionMeta() {
        if (readOnlyActiveChat()) return
        val chat = uiState.activeChat ?: return
        val repo = repository ?: return
        val runtimeId = chat.runtimeSessionId
        viewModelScope.launch {
            uiState = uiState.copy(modelOptionsLoading = true)
            val choices = async { runCatching { repo.sessionModelOptions(chat.profile) }.getOrDefault(emptyList()) }
            val usage = async { runCatching { repo.sessionUsage(runtimeId, chat.profile) }.getOrNull() }
            // Mid-turn the live session.usage ticks carry the ring; an estimate would only lag behind them.
            val breakdown = async {
                if (chat.running) null else runCatching { repo.contextBreakdown(runtimeId, chat.profile) }.getOrNull()
            }
            val resolvedChoices = choices.await()
            val resolvedBreakdown = breakdown.await()
            val resolvedUsage = (usage.await() ?: resolvedBreakdown?.let { SessionUsage() })?.withContextFrom(resolvedBreakdown)
            if (uiState.activeChat?.runtimeSessionId == runtimeId && repository === repo) {
                val previous = uiState.sessionUsage
                uiState = uiState.copy(
                    sessionModelChoices = resolvedChoices,
                    sessionUsage = if (resolvedUsage != null && resolvedUsage.contextLimit == 0L && previous != null && previous.contextLimit > 0L) {
                        resolvedUsage.copy(contextUsed = previous.contextUsed, contextLimit = previous.contextLimit, contextEstimated = previous.contextEstimated)
                    } else resolvedUsage ?: previous,
                    modelOptionsLoading = false
                )
            }
        }
    }

    fun switchSessionModel(choice: SessionModelChoice, reasoning: String = uiState.activeChat?.reasoningEffort.orEmpty()) {
        if (readOnlyActiveChat()) return
        val chat = uiState.activeChat ?: return
        val repo = repository ?: return
        if (chat.running) {
            uiState = uiState.copy(snackbar = string(R.string.i18n_vm_stop_before_model))
            return
        }
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching { repo.switchSessionModel(chat.runtimeSessionId, chat.profile, choice.provider, choice.model, reasoning) }
                .onSuccess { result ->
                    val current = uiState.activeChat
                    if (current?.runtimeSessionId != chat.runtimeSessionId) return@onSuccess
                    if (result.confirmRequired) {
                        uiState = uiState.copy(
                            loading = false,
                            pendingSessionModelChange = PendingSessionModelChange(
                                chat.runtimeSessionId, chat.profile, choice.provider, choice.model, reasoning,
                                result.confirmMessage.ifBlank { "Hermes requires confirmation before using this model." }
                            )
                        )
                    } else {
                        sessionModelPins[chat.runtimeSessionId] = SessionModelPin(
                            chat.profile, choice.provider, choice.model, reasoning, ensureOnNextPrompt = true
                        )
                        uiState = uiState.copy(
                            loading = false,
                            activeChat = current.copy(provider = choice.provider, model = choice.model, reasoningEffort = reasoning),
                            snackbar = string(R.string.i18n_vm_model_switched)
                        )
                        refreshSessionMeta()
                    }
                }
                .onFailure { uiState = uiState.copy(loading = false, error = it.message) }
        }
    }

    fun confirmSessionModelChange() {
        val pending = uiState.pendingSessionModelChange ?: return
        val repo = repository ?: return
        val chat = uiState.activeChat ?: return
        if (chat.runtimeSessionId != pending.runtimeSessionId) {
            uiState = uiState.copy(pendingSessionModelChange = null)
            return
        }
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, pendingSessionModelChange = null, error = null)
            runCatching {
                repo.switchSessionModel(
                    pending.runtimeSessionId, pending.profile, pending.provider, pending.model, pending.reasoning,
                    confirmExpensive = true
                )
            }.onSuccess {
                val current = uiState.activeChat
                if (current?.runtimeSessionId == pending.runtimeSessionId) {
                    sessionModelPins[pending.runtimeSessionId] = SessionModelPin(
                        pending.profile, pending.provider, pending.model, pending.reasoning, ensureOnNextPrompt = true
                    )
                    uiState = uiState.copy(
                        loading = false,
                        activeChat = current.copy(
                            provider = pending.provider, model = pending.model, reasoningEffort = pending.reasoning
                        ),
                        snackbar = string(R.string.i18n_vm_model_switched)
                    )
                    refreshSessionMeta()
                }
            }.onFailure { uiState = uiState.copy(loading = false, error = it.message) }
        }
    }

    fun cancelSessionModelChange() { uiState = uiState.copy(pendingSessionModelChange = null) }

    /**
     * The voice assistant's model for the open voice chat, session-scoped and silent (no snackbar). A blank [model]
     * keeps the profile's model and only sets [reasoning]; a blank [reasoning] leaves it as it is.
     * Returns false when nothing could be applied (no chat, a turn running, or the server refused).
     */
    suspend fun applyVoiceModel(provider: String, model: String, reasoning: String): Boolean {
        val chat = uiState.activeChat ?: return false
        val repo = repository ?: return false
        if (chat.running) return false
        val runtime = chat.runtimeSessionId
        if (model.isNotBlank() && (chat.model != model || chat.provider != provider || chat.reasoningEffort != reasoning)) {
            val result = runCatching { repo.switchSessionModel(runtime, chat.profile, provider, model, reasoning) }
                .onFailure { android.util.Log.w("HermesAssist", "voice model switch failed: ${it.message}") }.getOrNull() ?: return false
            if (result.confirmRequired) return false
            sessionModelPins[runtime] = SessionModelPin(chat.profile, provider, model, reasoning, ensureOnNextPrompt = true)
            uiState.activeChat?.takeIf { it.runtimeSessionId == runtime }?.let {
                uiState = uiState.copy(activeChat = it.copy(provider = provider, model = model, reasoningEffort = reasoning))
            }
        } else if (model.isBlank() && reasoning.isNotBlank() && chat.reasoningEffort != reasoning) {
            runCatching { repo.setSessionReasoning(runtime, chat.profile, reasoning) }.getOrNull() ?: return false
            sessionModelPins[runtime]?.let { sessionModelPins[runtime] = it.copy(reasoning = reasoning) }
            uiState.activeChat?.takeIf { it.runtimeSessionId == runtime }?.let {
                uiState = uiState.copy(activeChat = it.copy(reasoningEffort = reasoning))
            }
        }
        return true
    }

    fun setSessionReasoning(level: String) {
        if (readOnlyActiveChat()) return
        val chat = uiState.activeChat ?: return
        val repo = repository ?: return
        if (chat.running) return
        viewModelScope.launch {
            runCatching { repo.setSessionReasoning(chat.runtimeSessionId, chat.profile, level) }
                .onSuccess {
                    val current = uiState.activeChat
                    if (current?.runtimeSessionId == chat.runtimeSessionId) {
                        sessionModelPins[chat.runtimeSessionId]?.let { pin ->
                            sessionModelPins[chat.runtimeSessionId] = pin.copy(reasoning = level)
                        }
                        uiState = uiState.copy(activeChat = current.copy(reasoningEffort = level), snackbar = string(R.string.i18n_vm_reasoning, level))
                    }
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    private fun composerKey(chat: ActiveChat): String = buildString {
        append(uiState.activeConnectionId ?: uiState.savedConfig?.id ?: "gateway")
        append(':').append(chat.profile)
        append(':').append(chat.storedSessionId)
    }

    private fun loadChatEnhancements(chat: ActiveChat, draft: String = "") {
        val key = composerKey(chat)
        val runtime = chat.runtimeSessionId
        // Until its own draft has loaded, what is on screen is not this chat's: nothing saves it under this chat's key.
        composerKeeper.beginLoad()
        // Its waiting messages come from the outbox at once; they never depend on the draft loading.
        refreshOutboxView()
        viewModelScope.launch {
            val saved = composerKeeper.load(key, chat.storedSessionId) { saved ->
                if (uiState.activeChat?.runtimeSessionId != runtime) return@load false
                uiState = uiState.copy(
                    chatDraft = draft.ifBlank { saved.draft },
                    composerAttachments = saved.attachments,
                    reasoningText = "",
                    liveStatuses = emptyList(),
                    artifactSuggestions = emptyList()
                )
                true
            } ?: return@launch
            if (saved.queue.isNotEmpty()) {
                // A queue an older version kept in this composer moves into the outbox, and leaves the composer only
                // once the outbox has it on disk (Shomer t_737920a6). If the outbox cannot write it, the composer keeps
                // it untouched (the next open tries again) and the chat says so.
                val moved = composerKeeper.migrateLegacy(key) { queue ->
                    outbox.importLegacy(key, chat.storedSessionId, chat.profile, queue)
                }
                if (moved == com.nousresearch.hermesmobile.data.LegacyMove.KEPT) {
                    uiState = uiState.copy(error = string(R.string.queue_import_failed))
                }
            }
            if (draft.isNotBlank()) persistComposerSoon()
            refreshSessionMeta()
            // Its turn ended while the chat was closed: what was queued for it goes out now.
            uiState.activeChat?.takeIf { !it.readOnly && !it.running }?.let { drainQueuedPromptSoon(it.runtimeSessionId) }
            // One refused while the gateway's turn ran keeps being tried while the chat is open (t_cde1eeab).
            if (outbox.entries(key).firstOrNull()?.state == com.nousresearch.hermesmobile.data.Outbox.BUSY) retryHeldSoon(runtime)
        }
    }

    private fun persistComposerSoon(immediate: Boolean = false) {
        val chat = uiState.activeChat?.takeUnless { it.readOnly } ?: return
        val key = composerKey(chat)
        // Only this chat's own draft, once it has loaded (Shomer t_478c28f5): never the screen of the chat before it.
        val token = composerKeeper.token(key) ?: return
        val snapshot = ChatComposerStore.State(uiState.chatDraft, uiState.composerAttachments)
        composerSaveJob?.cancel()
        composerSaveJob = viewModelScope.launch {
            if (!immediate) delay(350)
            composerKeeper.persist(key, token, snapshot)
        }
    }

    /** Navigation/gateway switches cancel ViewModel child jobs, so flush the latest draft first (if it is this chat's). */
    private fun persistCurrentComposerNow() {
        val chat = uiState.activeChat?.takeUnless { it.readOnly } ?: return
        val key = composerKey(chat)
        composerSaveJob?.cancel()
        composerSaveJob = null
        composerKeeper.persistNow(key, composerKeeper.token(key), ChatComposerStore.State(uiState.chatDraft, uiState.composerAttachments))
    }

    fun setIncludeArchivedSessions(enabled: Boolean) {
        if (uiState.includeArchivedSessions == enabled) return
        uiState = uiState.copy(includeArchivedSessions = enabled)
        refreshSessions()
    }

    fun refreshAll(background: Boolean = false) {
        val repo = repository ?: return
        val generation = ++refreshGeneration
        viewModelScope.launch {
            uiState = uiState.copy(refreshing = true, loading = if (background) uiState.loading else true, error = null)
            runCatching {
                val profiles = runCatching { repo.rpcProfiles() }.getOrElse { repo.rest.profiles() }
                val selected = uiState.selectedProfile.takeIf { current -> profiles.any { it.name == current } }
                    ?: profiles.firstOrNull()?.name
                    ?: "default"

                coroutineScope {
                    val sessions = async { repo.rest.sessionsPage("all", limit = SESSION_PAGE_SIZE, offset = 0, includeArchived = uiState.includeArchivedSessions) }
                    val cron = async { repo.rest.cronJobs("all") }
                    val cronTargets = async { runCatching { repo.rest.cronDeliveryTargets(selected) }.getOrDefault(listOf(CronDeliveryTarget("local", "Local"))) }
                    val cronBlueprints = async { runCatching { repo.rest.cronBlueprints(selected) }.getOrDefault(emptyList()) }
                    val messaging = async { repo.rest.messagingPlatforms(selected) }
                    val pairing = async { repo.rest.pairing(selected) }
                    val webhooks = async { runCatching { repo.rest.webhooks(selected) }.getOrDefault(WebhookState()) }

                    InitialSnapshot(
                        profiles = profiles,
                        selectedProfile = selected,
                        sessions = sessions.await(),
                        cron = cron.await(),
                        cronTargets = cronTargets.await(),
                        cronBlueprints = cronBlueprints.await(),
                        messaging = messaging.await(),
                        pairing = pairing.await(),
                        webhooks = webhooks.await()
                    )
                }
            }.onSuccess { snapshot ->
                if (generation != refreshGeneration || repository !== repo) return@onSuccess
                if (snapshot.selectedProfile != uiState.savedConfig?.selectedProfile) {
                    uiState.savedConfig?.copy(selectedProfile = snapshot.selectedProfile)?.let {
                        persistActiveConfig(it, makeActive = true)
                    }
                }
                refreshKanbanAvailability(snapshot.selectedProfile)
                uiState = uiState.copy(
                    profiles = snapshot.profiles,
                    sessions = snapshot.sessions.sessions,
                    sessionsHasMore = snapshot.sessions.hasMore,
                    cronJobs = snapshot.cron,
                    cronDeliveryTargets = snapshot.cronTargets,
                    cronBlueprints = snapshot.cronBlueprints,
                    selectedProfile = snapshot.selectedProfile,
                    capabilityProfile = uiState.capabilityProfile.takeIf { p -> snapshot.profiles.any { it.name == p } } ?: snapshot.selectedProfile,
                    messaging = snapshot.messaging,
                    pendingPairing = snapshot.pairing.first,
                    approvedPairing = snapshot.pairing.second,
                    webhooks = snapshot.webhooks,
                    loading = false,
                    refreshing = false,
                    error = null
                )
                // The bots page is the start page: its roster and channels are built here on connect, not only on entry.
                if (uiState.section == MainSection.BOTS && uiState.activeChat == null) {
                    refreshBotRoster()
                    if (uiState.activeGroup == null) refreshGroups()
                }
            }.onFailure {
                if (generation == refreshGeneration) {
                    uiState = uiState.copy(loading = false, refreshing = false, error = it.message)
                }
            }
        }
    }

    private data class InitialSnapshot(
        val profiles: List<HermesProfile>,
        val selectedProfile: String,
        val sessions: SessionListPage,
        val cron: List<CronJob>,
        val cronTargets: List<CronDeliveryTarget>,
        val cronBlueprints: List<AutomationBlueprint>,
        val messaging: List<MessagingPlatform>,
        val pairing: Pair<List<PairingUser>, List<PairingUser>>,
        val webhooks: WebhookState
    )

    private fun refreshProfiles(then: () -> Unit = {}) {
        val repo = repository ?: return
        viewModelScope.launch {
            runCatching { repo.rpcProfiles() }.recoverCatching { repo.rest.profiles() }
                .onSuccess { profiles ->
                    if (repository !== repo) return@onSuccess
                    val selected = uiState.selectedProfile.takeIf { current -> profiles.any { it.name == current } }
                        ?: profiles.firstOrNull()?.name ?: "default"
                    profiles.filterNot { it.hasAvatar }.forEach {
                        dropAvatarCache(it.name, markMissing = true)
                    }
                    uiState = uiState.copy(profiles = profiles, selectedProfile = selected)
                    uiState.activeConnectionId?.let { prefetchPushAvatars(repo, it, profiles) }
                    then()
                }
        }
    }

    private var botActivityJob: Job? = null

    /** A turn ended while Bots is on screen: its rows' last message and order follow, batched over a burst. */
    private fun refreshBotActivitySoon() {
        botActivityJob?.cancel()
        botActivityJob = viewModelScope.launch {
            delay(1_500)
            if (uiState.section == MainSection.BOTS && uiState.activeChat == null) refreshProfiles(then = ::refreshBotRoster)
        }
    }



    private fun clearAvatarCache() {
        avatarAssets.clear()
        avatarMissing.clear()
        avatarCacheOrder.clear()
    }

    private fun dropAvatarCache(name: String, markMissing: Boolean = false) {
        avatarAssets.remove(name)
        avatarCacheOrder.remove(name)
        if (markMissing) { avatarMissing.add(name); savePushAvatar(name, null) } else avatarMissing.remove(name)
    }

    private fun cacheAvatar(name: String, data: String) {
        avatarMissing.remove(name)
        avatarAssets[name] = data
        savePushAvatar(name, data)
        avatarCacheOrder.remove(name)
        avatarCacheOrder.addLast(name)
        while (avatarCacheOrder.size > MAX_AVATAR_CACHE_ITEMS) {
            val evicted = avatarCacheOrder.removeFirst()
            avatarAssets.remove(evicted)
        }
    }

    /** The photo a push draws, saved for the server on screen with the bot's `hermes-bots` revision and name. */
    private fun savePushAvatar(name: String, data: String?) {
        val connection = uiState.activeConnectionId ?: return
        val bot = uiState.profiles.firstOrNull { it.name == name }
        com.nousresearch.hermesmobile.push.PushAvatars.save(getApplication(), connection, name, data,
            bot?.uiMetaRevisions?.get(com.nousresearch.hermesmobile.data.HermesRepository.BOT_META_KEY), bot?.label)
    }

    private var pushAvatarJob: Job? = null

    /**
     * After a roster load: every bot whose saved push photo is missing or was saved under another `hermes-bots`
     * revision is fetched now, one at a time, so a push later renders the photo without a network call. Names are
     * kept current too. Bound to the repository it started on; a connection change cancels it.
     */
    private fun prefetchPushAvatars(repo: HermesRepository, connection: String, profiles: List<HermesProfile>) {
        val app = getApplication<android.app.Application>()
        pushAvatarJob?.cancel()
        pushAvatarJob = viewModelScope.launch {
            for (bot in profiles) {
                if (repository !== repo) return@launch
                val revision = bot.uiMetaRevisions[com.nousresearch.hermesmobile.data.HermesRepository.BOT_META_KEY]
                val saved = com.nousresearch.hermesmobile.push.PushAvatars.savedRevision(app, connection, bot.name)
                val hasFile = com.nousresearch.hermesmobile.push.PushAvatars.hasPhoto(app, connection, bot.name)
                if (!com.nousresearch.hermesmobile.push.PushAvatars.stale(saved, revision, hasFile, bot.hasAvatar)) {
                    com.nousresearch.hermesmobile.push.PushAvatars.saveLabel(app, connection, bot.name, bot.label)
                    continue
                }
                val data = if (bot.hasAvatar) runCatching { repo.getBotAvatar(bot.name) }.getOrElse { continue } else null
                if (repository !== repo) return@launch
                withContext(Dispatchers.IO) {
                    com.nousresearch.hermesmobile.push.PushAvatars.save(app, connection, bot.name, data, revision, bot.label)
                }
            }
        }
    }

    fun ensureAvatar(profile: HermesProfile, force: Boolean = false) {
        val repo = repository ?: return
        if (!profile.hasAvatar) {
            dropAvatarCache(profile.name, markMissing = true)
            return
        }
        if (!force && (avatarAssets.containsKey(profile.name) || profile.name in avatarMissing)) return
        if (!avatarLoading.add(profile.name)) return
        viewModelScope.launch {
            runCatching { repo.getBotAvatar(profile.name) }
                .onSuccess { data ->
                    if (data.isNullOrBlank()) {
                        dropAvatarCache(profile.name, markMissing = true)
                    } else {
                        cacheAvatar(profile.name, data)
                    }
                }
            avatarLoading.remove(profile.name)
        }
    }

    fun refreshBotRoster() {
        val activeConfig = uiState.savedConfig ?: return
        val activeId = activeConfig.id
        val connections = uiState.connections
        val localProfiles = uiState.profiles
        val currentInstall = uiState.status?.installId.orEmpty()
        val localLink = uiState.groupCapabilities?.roomLink?.enabled == true
        val immediate = localProfiles.filter { it.isBot }.map {
            RoutedBot(activeId, activeConfig.displayLabel, currentInstall, it, reachable = true, activeConnection = true, roomLinkEnabled = localLink)
        }
        uiState = uiState.copy(botRoster = immediate, botRosterLoading = true)
        // The Routines tab and its dot read the same bots' chats (throttled; a no-op while one read is running).
        refreshRoutines()
        val generation = connectionGeneration
        viewModelScope.launch {
            val remoteRows = coroutineScope {
                connections.filter { it.id != activeId && it.baseUrl.isNotBlank() && it.hasCredential }.map { cfg ->
                    async {
                        runCatching {
                            val rest = HermesRestClient(cfg, onConfigUpdated = { updated -> store.save(updated, makeActive = false) })
                            val status = rest.status()
                            rest.profiles().filter { it.isBot }.map { profile ->
                                RoutedBot(cfg.id, cfg.displayLabel, status.installId, profile, reachable = true, activeConnection = false)
                            }
                        }.getOrElse { emptyList() }
                    }
                }.map { it.await() }.flatten()
            }
            if (generation == connectionGeneration && uiState.activeConnectionId == activeId) {
                uiState = uiState.copy(
                    botRoster = (immediate + remoteRows).distinctBy { it.routeKey }
                        .sortedWith(botRosterOrder),
                    botRosterLoading = false
                )
            }
        }
    }

    fun createManagedProfile(name: String, description: String, cloneFrom: String?) {
        val repo = repository ?: return
        val clean = name.trim().lowercase()
        if (!Regex("^[a-z0-9][a-z0-9_-]{0,63}$").matches(clean)) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_profile_name_rule))
            return
        }
        viewModelScope.launch {
            uiState = uiState.copy(profileActionBusy = true, error = null)
            runCatching { repo.rest.createProfile(clean, description.trim(), cloneFrom = cloneFrom) }
                .onSuccess { uiState = uiState.copy(profileActionBusy = false, snackbar = string(R.string.i18n_vm_profile_created)); refreshProfiles() }
                .onFailure { uiState = uiState.copy(profileActionBusy = false, error = it.message) }
        }
    }

    fun renameManagedProfile(profile: HermesProfile, newName: String) {
        val repo = repository ?: return
        if (profile.isDefault) { uiState = uiState.copy(error = string(R.string.i18n_vm_default_rename)); return }
        val clean = newName.trim().lowercase()
        if (!Regex("^[a-z0-9][a-z0-9_-]{0,63}$").matches(clean)) return
        viewModelScope.launch {
            uiState = uiState.copy(profileActionBusy = true, error = null)
            runCatching { repo.rest.renameProfile(profile.name, clean) }
                .onSuccess { uiState = uiState.copy(profileActionBusy = false, snackbar = string(R.string.i18n_vm_profile_renamed)); refreshProfiles(); refreshAll(background = true) }
                .onFailure { uiState = uiState.copy(profileActionBusy = false, error = it.message) }
        }
    }

    fun deleteManagedProfile(profile: HermesProfile) {
        val repo = repository ?: return
        if (profile.isDefault) return
        viewModelScope.launch {
            uiState = uiState.copy(profileActionBusy = true, error = null)
            runCatching { repo.rest.deleteProfile(profile.name) }
                .onSuccess { uiState = uiState.copy(profileActionBusy = false, snackbar = string(R.string.i18n_vm_profile_deleted)); refreshProfiles(); refreshAll(background = true) }
                .onFailure { uiState = uiState.copy(profileActionBusy = false, error = it.message) }
        }
    }

    fun exportManagedProfile(profile: HermesProfile) {
        val repo = repository ?: return
        viewModelScope.launch {
            uiState = uiState.copy(profileActionBusy = true, error = null)
            runCatching { repo.rest.exportProfile(profile.name) }
                .onSuccess { result ->
                    val archive = result.optString("archive")
                    uiState = uiState.copy(profileActionBusy = false, lastProfileExport = archive, snackbar = if (archive.isBlank()) string(R.string.i18n_vm_export_done) else string(R.string.i18n_vm_exported_to, archive))
                }
                .onFailure { uiState = uiState.copy(profileActionBusy = false, error = it.message) }
        }
    }

    fun importManagedProfile(archive: String, name: String?) {
        val repo = repository ?: return
        if (archive.isBlank()) return
        viewModelScope.launch {
            uiState = uiState.copy(profileActionBusy = true, error = null)
            runCatching { repo.rest.importProfile(archive.trim(), name?.trim()?.takeIf { it.isNotBlank() }) }
                .onSuccess { result -> uiState = uiState.copy(profileActionBusy = false, snackbar = string(R.string.i18n_vm_imported, result.optString("name").ifBlank { "profile" })); refreshProfiles(); refreshAll(background = true) }
                .onFailure { uiState = uiState.copy(profileActionBusy = false, error = it.message) }
        }
    }

    fun refreshGroups() {
        val repo = repository ?: return
        if (uiState.groupsLoading) return
        uiState = uiState.copy(groupsLoading = true, groupError = null)
        viewModelScope.launch {
            runCatching {
                val caps = repo.groupCapabilities()
                if ("groups.list" !in caps.methods) error("This Hermes gateway does not expose hosted Group Chats")
                caps to repo.groupRooms()
            }.onSuccess { (caps, rooms) ->
                uiState = uiState.copy(
                    groupCapabilities = caps,
                    groupRooms = rooms.filter { it.active }.sortedByDescending { it.updatedAt },
                    groupsLoading = false,
                    groupError = null
                )
                refreshBotRoster()
                roomCache()?.saveList(uiState.groupRooms, uiState.groupPreviews)
                refreshGroupUnread(repo, rooms.filter { it.active })
                refreshGroupPreviews(repo, rooms.filter { it.active })
            }.onFailure {
                uiState = uiState.copy(groupsLoading = false, groupError = it.message)
            }
        }
    }

    private val previewSeqSeen = mutableMapOf<String, Long>()

    /** Newest real message per room from the existing groups.log (tail window only); re-fetched only when latestSeq moves. */
    private fun refreshGroupPreviews(repo: com.nousresearch.hermesmobile.data.HermesRepository, rooms: List<GroupRoom>) {
        viewModelScope.launch {
            val out = uiState.groupPreviews.toMutableMap()
            for (room in rooms) {
                if (previewSeqSeen[room.roomId] == room.latestSeq && out.containsKey(room.roomId)) continue
                runCatching {
                    var window = 40L
                    var found: com.nousresearch.hermesmobile.data.RoomPreview? = null
                    for (i in 0 until 3) {
                        val page = repo.groupLog(room.roomId, (room.latestSeq - window).coerceAtLeast(0L), 200)
                        found = com.nousresearch.hermesmobile.data.RoomPreviews.last(room, page.events)
                        if (found != null || room.latestSeq - window <= 0L) break
                        window *= 5
                    }
                    found
                }.getOrNull()?.let { out[room.roomId] = it; previewSeqSeen[room.roomId] = room.latestSeq }
            }
            val ids = rooms.map { it.roomId }.toSet()
            out.keys.retainAll(ids)
            uiState = uiState.copy(
                groupPreviews = out,
                groupRooms = com.nousresearch.hermesmobile.data.RoomPreviews.sorted(uiState.groupRooms, out)
            )
            roomCache()?.saveList(uiState.groupRooms, out)
        }
    }

    /** Only rooms whose newest seq moved past the saved marker are fetched (events since the marker, a few pages). */
    private fun refreshGroupUnread(repo: com.nousresearch.hermesmobile.data.HermesRepository, rooms: List<GroupRoom>) {
        val prefs = getApplication<android.app.Application>().getSharedPreferences("hermes_room_read", android.content.Context.MODE_PRIVATE)
        viewModelScope.launch {
            val counts = mutableMapOf<String, Int>()
            for (room in rooms) {
                val saved = com.nousresearch.hermesmobile.data.RoomRead.load(prefs, room.roomId) ?: continue
                if (room.latestSeq <= saved) continue
                runCatching {
                    val events = mutableListOf<GroupEvent>()
                    var cursor = saved
                    for (i in 0 until 4) {
                        val page = repo.groupLog(room.roomId, cursor)
                        events += page.events
                        if (!page.hasMore || page.cursor <= cursor) break
                        cursor = page.cursor
                    }
                    com.nousresearch.hermesmobile.data.RoomRead.listUnread(events, saved)
                }.getOrNull()?.takeIf { it > 0 }?.let { counts[room.roomId] = it }
            }
            uiState = uiState.copy(groupUnread = counts)
        }
    }

    fun createGroup(name: String, memberRouteKeys: Set<String>) {
        val repo = repository ?: return
        val members = uiState.botRoster.filter { it.routeKey in memberRouteKeys }
        if (members.size !in 2..6) {
            uiState = uiState.copy(error = string(R.string.i18n_vm_group_size))
            return
        }
        val roomName = name.trim()
        if (roomName.isBlank()) return
        viewModelScope.launch {
            uiState = uiState.copy(groupActionBusy = true, error = null)
            runCatching {
                if (members.all { it.activeConnection }) {
                    // Preserve the alpha4 same-gateway wire shape for older Hermes gateways:
                    // pre-RoomLink strict schemas do not know the member.target field.
                    repo.createGroupRoom(roomName, members.map { it.profile })
                } else {
                    repo.createRoutedGroupRoom(roomName, members, uiState.connections) { updated ->
                        store.save(updated, makeActive = false)
                    }
                }
            }
                .onSuccess { room ->
                    uiState = uiState.copy(
                        groupActionBusy = false,
                        groupRooms = (listOf(room) + uiState.groupRooms).distinctBy { it.roomId },
                        snackbar = string(R.string.i18n_vm_group_created)
                    )
                    openGroup(room)
                }
                .onFailure { uiState = uiState.copy(groupActionBusy = false, error = it.message) }
        }
    }

    /**
     * A tap always opens the room at once: saved messages (if any) are shown, and the sync with the gateway runs
     * behind them. Nothing here waits on the network, and a missing connection is a status line, not a dead tap.
     */
    fun openGroup(room: GroupRoom) {
        // A navigation: an open still in flight (e.g. "Talk to …") never lands over the channel, and its note is dropped.
        navigate()
        val generation = ++groupGeneration
        groupPollingJob?.cancel()
        val cached = roomCache()?.loadRoom(room.roomId)
        val cachedMax = cached?.events?.maxOfOrNull { it.seq }
        // Forward-only replay: reuse the saved tail only when what's missing fits in a few pages; otherwise start from the live tail.
        val usable = cached != null && cachedMax != null && room.latestSeq - cachedMax <= GROUP_CACHE_MAX_GAP
        val events = if (usable) cached!!.events else emptyList()
        val cursor = if (usable) cachedMax!! else (room.latestSeq - GROUP_TAIL_WINDOW).coerceAtLeast(0L)
        uiState = uiState.copy(
            activeGroup = ActiveGroupRoom(
                room = room, events = events, cursor = cursor, latestSeq = maxOf(room.latestSeq, cachedMax ?: 0L),
                link = if (repository == null || !networkOnline) RoomLink.OFFLINE else RoomLink.CONNECTING,
                approvalCards = approvalStore.load(com.nousresearch.hermesmobile.data.ChannelView.STORE_PROFILE, room.roomId)
            ),
            groupsLoading = false, groupError = null, groupActionBusy = false
        )
        startGroupPolling(room.roomId, generation, immediate = true)
    }

    fun closeGroup() {
        groupGeneration += 1
        groupPollingJob?.cancel()
        groupPollingJob = null
        uiState = uiState.copy(activeGroup = null, groupActionBusy = false)
        refreshGroups()
    }

    /** "All channels" on the bots page (open = true) and back from it. Opening it is a navigation, like a channel. */
    fun showChannels(open: Boolean) {
        if (open) navigate()
        uiState = uiState.copy(channelsListOpen = open)
        if (open) refreshGroups()
    }

    /**
     * The full-screen Search palette opens (drawer, Home pill) or closes (dismiss, or just before running a result).
     * Not a navigation: the screen behind it stays. But what is visible changes, so the uiState setter reconciles: a
     * waiting Talk note is discarded, approval cards go to the dialog and come back as cards when Search closes.
     */
    fun showSearch(open: Boolean) {
        uiState = uiState.copy(searchOpen = open)
    }

    private fun startGroupPolling(roomId: String, generation: Long, immediate: Boolean = false) {
        groupPollingJob?.cancel()
        groupPollingJob = viewModelScope.launch {
            var first = immediate
            while (appForeground && generation == groupGeneration && uiState.activeGroup?.room?.roomId == roomId) {
                val current = uiState.activeGroup ?: break
                if (!first) {
                    val delayMs = if (current.driver.working || current.driver.pendingActions.isNotEmpty()) 900L else 2_500L
                    delay(delayMs)
                }
                first = false
                if (generation != groupGeneration || uiState.activeGroup?.room?.roomId != roomId) break
                val repo = repository
                if (repo == null || !networkOnline) { setGroupLink(roomId, generation, RoomLink.OFFLINE); continue }
                runCatching { repo.pollGroupRoom(current) }
                    .onSuccess { updated ->
                        val latest = uiState.activeGroup
                        if (generation == groupGeneration && latest?.room?.roomId == roomId) {
                            // Never let a slow poll move the monotonic cursor backwards.
                            val merged = com.nousresearch.hermesmobile.data.RoomCache.merge(latest.events, updated.events, Int.MAX_VALUE).takeLast(1200)
                            noteRoomApprovals(roomId, updated.driver.pendingActions)
                            uiState = uiState.copy(activeGroup = updated.copy(
                                // Composer state belongs to the latest snapshot, not the one this poll started from.
                                composerAttachments = latest.composerAttachments,
                                replyThreadId = latest.replyThreadId,
                                approvalCards = latest.approvalCards,
                                cursor = maxOf(latest.cursor, updated.cursor),
                                latestSeq = maxOf(latest.latestSeq, updated.latestSeq),
                                events = merged,
                                link = RoomLink.LIVE
                            ))
                            if (merged.lastOrNull()?.seq != latest.events.lastOrNull()?.seq || latest.link != RoomLink.LIVE) {
                                roomCache()?.saveRoom(updated.room, merged)
                            }
                        }
                    }
                    .onFailure { setGroupLink(roomId, generation, RoomLink.OFFLINE) }
            }
        }
    }

    private fun setGroupLink(roomId: String, generation: Long, link: RoomLink) {
        val a = uiState.activeGroup ?: return
        if (generation == groupGeneration && a.room.roomId == roomId && a.link != link) uiState = uiState.copy(activeGroup = a.copy(link = link))
    }

    fun sendGroupMessage(text: String) {
        val repo = repository ?: return
        val active = uiState.activeGroup ?: return
        val value = text.trim()
        val attachments = active.composerAttachments
        if ((value.isBlank() && attachments.isEmpty()) || uiState.groupActionBusy) return
        val threadId = active.replyThreadId
        viewModelScope.launch {
            uiState = uiState.copy(groupActionBusy = true, error = null)
            runCatching {
                val files = attachments.map { item ->
                    Triple(item.name, item.mimeType, withContext(Dispatchers.IO) { readAttachmentBytes(item) })
                }
                repo.sendGroupMessage(active.room.roomId, value, threadId, files)
            }
                .onSuccess { event ->
                    val current = uiState.activeGroup
                    if (current?.room?.roomId == active.room.roomId) {
                        uiState = uiState.copy(
                            activeGroup = current.copy(
                                events = (current.events + event).associateBy { it.seq }.values.sortedBy { it.seq },
                                cursor = maxOf(current.cursor, event.seq),
                                latestSeq = maxOf(current.latestSeq, event.seq),
                                replyThreadId = null,
                                composerAttachments = current.composerAttachments.filterNot { sent -> attachments.any { it.id == sent.id } }
                            ),
                            groupActionBusy = false
                        )
                    }
                }
                // Files stay in the composer on failure so the send can be retried.
                .onFailure { uiState = uiState.copy(groupActionBusy = false, error = it.message) }
        }
    }

    /**
     * Voice note in a room. Room messages can't be edited, so the note stays a local pending bubble ("Transcribing…")
     * until the gateway returns the text, then goes out as one message: transcript + audio. On failure it stays local
     * with Retry (transcribe again) or "Send audio only" (placeholder text).
     */
    fun sendGroupVoiceNote(file: java.io.File, durationMs: Long) {
        val active = uiState.activeGroup
        if (repository == null || active == null) { file.delete(); return }
        val note = PendingVoiceNote(UUID.randomUUID().toString(), active.room.roomId, active.replyThreadId, file.path, durationMs)
        uiState = uiState.copy(pendingVoice = uiState.pendingVoice + note, activeGroup = active.copy(replyThreadId = null))
        transcribeAndPost(note.id)
    }

    /** Voice note in a 1:1 chat: same pending bubble as rooms, then transcript text + the audio as a normal attachment. */
    fun sendChatVoiceNote(file: java.io.File, durationMs: Long) {
        val chat = uiState.activeChat
        if (repository == null || chat == null || chat.readOnly) { file.delete(); return }
        val note = PendingVoiceNote(UUID.randomUUID().toString(), "chat:${chat.storedSessionId}", null, file.path, durationMs, profile = chat.profile)
        uiState = uiState.copy(pendingVoice = uiState.pendingVoice + note)
        transcribeAndPost(note.id)
    }

    private fun postChatVoice(id: String, transcript: String?) {
        val note = uiState.pendingVoice.firstOrNull { it.id == id } ?: return
        val chat = uiState.activeChat
        if (chat == null || chat.readOnly || "chat:${chat.storedSessionId}" != note.roomId || chat.profile != note.profile) {
            updatePendingVoice(id) { it.copy(failed = true, error = "Open the chat to send this note") }
            return
        }
        val file = java.io.File(note.filePath)
        if (!file.exists()) { updatePendingVoice(id) { it.copy(failed = true, error = "Recording is gone") }; return }
        val attachment = ComposerAttachment(
            id = UUID.randomUUID().toString(), uri = Uri.fromFile(file).toString(),
            name = com.nousresearch.hermesmobile.data.VoiceNotes.fileName(note.durationMs, System.currentTimeMillis()),
            mimeType = "audio/mp4", size = file.length()
        )
        val text = com.nousresearch.hermesmobile.data.VoiceNotes.messageText(transcript)
        // The file stays in the cache dir: the upload reads it after this hand-off. In the outbox first, then off the list.
        val entry = enqueueSend(chat, text, listOf(attachment))
            ?: run { updatePendingVoice(id) { it.copy(failed = true, error = "Could not save the note to send") }; return }
        uiState = uiState.copy(pendingVoice = uiState.pendingVoice.filterNot { it.id == id })
        startIfHead(chat, entry)
    }

    fun retryGroupVoice(id: String) {
        val note = uiState.pendingVoice.firstOrNull { it.id == id && it.failed } ?: return
        updatePendingVoice(id) { it.copy(failed = false, error = null) }
        if (note.transcript != null) postVoice(id, note.transcript) else transcribeAndPost(id)
    }

    fun sendGroupVoiceAudioOnly(id: String) {
        if (uiState.pendingVoice.none { it.id == id && it.failed }) return
        updatePendingVoice(id) { it.copy(failed = false, error = null) }
        postVoice(id, null)
    }

    fun discardGroupVoice(id: String) {
        uiState.pendingVoice.firstOrNull { it.id == id }?.let { java.io.File(it.filePath).delete() }
        uiState = uiState.copy(pendingVoice = uiState.pendingVoice.filterNot { it.id == id })
    }

    private fun updatePendingVoice(id: String, change: (PendingVoiceNote) -> PendingVoiceNote) {
        uiState = uiState.copy(pendingVoice = uiState.pendingVoice.map { if (it.id == id) change(it) else it })
    }

    private fun transcribeAndPost(id: String) {
        val repo = repository ?: return
        val note = uiState.pendingVoice.firstOrNull { it.id == id } ?: return
        val profile = note.profile ?: uiState.selectedProfile
        viewModelScope.launch {
            val started = System.currentTimeMillis()
            runCatching {
                val bytes = withContext(Dispatchers.IO) {
                    val f = java.io.File(note.filePath)
                    require(f.length() in 1..com.nousresearch.hermesmobile.data.VoiceNotes.MAX_BYTES) { "Recording is too large" }
                    f.readBytes()
                }
                val dataUrl = "data:audio/mp4;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                repo.rest.scopedApi(
                    profile, "/api/audio/transcribe", "POST",
                    JSONObject().put("data_url", dataUrl).put("mime_type", "audio/mp4"), com.nousresearch.hermesmobile.data.VoiceNotes.TRANSCRIBE_TIMEOUT_S
                ).optString("transcript").trim().also { require(it.isNotEmpty()) { "no speech recognised" } }
            }
                .onSuccess {
                    android.util.Log.i("HermesVoice", "transcribed ${note.durationMs / 1000}s note in ${System.currentTimeMillis() - started} ms")
                    updatePendingVoice(id) { n -> n.copy(transcript = it) }
                    postVoice(id, it)
                }
                .onFailure { e ->
                    android.util.Log.w("HermesVoice", "transcribe failed after ${System.currentTimeMillis() - started} ms: ${e.message}")
                    updatePendingVoice(id) { n -> n.copy(failed = true, error = e.message ?: "transcription failed") }
                }
        }
    }

    private fun postVoice(id: String, transcript: String?) {
        val repo = repository ?: return
        val note = uiState.pendingVoice.firstOrNull { it.id == id } ?: return
        if (note.profile != null) { postChatVoice(id, transcript); return }
        viewModelScope.launch {
            runCatching {
                val bytes = withContext(Dispatchers.IO) { java.io.File(note.filePath).readBytes() }
                val name = com.nousresearch.hermesmobile.data.VoiceNotes.fileName(note.durationMs, System.currentTimeMillis())
                repo.sendGroupMessage(
                    note.roomId, com.nousresearch.hermesmobile.data.VoiceNotes.messageText(transcript), note.threadId,
                    listOf(Triple(name, "audio/mp4", bytes)), voice = true
                )
            }
                .onSuccess { event ->
                    java.io.File(note.filePath).delete()
                    val current = uiState.activeGroup
                    uiState = uiState.copy(pendingVoice = uiState.pendingVoice.filterNot { it.id == id })
                    if (current?.room?.roomId == note.roomId) {
                        uiState = uiState.copy(
                            activeGroup = current.copy(
                                events = (current.events + event).associateBy { it.seq }.values.sortedBy { it.seq },
                                cursor = maxOf(current.cursor, event.seq),
                                latestSeq = maxOf(current.latestSeq, event.seq)
                            )
                        )
                    }
                }
                .onFailure { e -> updatePendingVoice(id) { n -> n.copy(failed = true, error = e.message ?: "send failed") } }
        }
    }

    fun addGroupAttachments(uris: List<Uri>) {
        val active = uiState.activeGroup ?: return
        val resolver = getApplication<Application>().contentResolver
        val existing = active.composerAttachments
        val room = (GroupAttachments.MAX_PER_MESSAGE - existing.size).coerceAtLeast(0)
        if (room == 0) {
            uiState = uiState.copy(snackbar = string(R.string.i18n_vm_max_attachments, GroupAttachments.MAX_PER_MESSAGE))
            return
        }
        val added = uris.take(room).mapNotNull { uri ->
            runCatching {
                runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                var name = uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
                var size = 0L
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = cursor.getString(it) ?: name }
                        cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = cursor.getLong(it) }
                    }
                }
                if (size > GroupAttachments.MAX_FILE_BYTES) throw IllegalArgumentException("$name is larger than 15 MB")
                ComposerAttachment(
                    id = UUID.randomUUID().toString(), uri = uri.toString(), name = name,
                    mimeType = resolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" }, size = size
                )
            }.onFailure { uiState = uiState.copy(error = it.message) }.getOrNull()
        }.filterNot { candidate -> existing.any { it.uri == candidate.uri } }
        val current = uiState.activeGroup?.takeIf { it.room.roomId == active.room.roomId } ?: return
        uiState = uiState.copy(activeGroup = current.copy(composerAttachments = (current.composerAttachments + added).take(GroupAttachments.MAX_PER_MESSAGE)))
    }

    fun removeGroupAttachment(id: String) {
        val active = uiState.activeGroup ?: return
        uiState = uiState.copy(activeGroup = active.copy(composerAttachments = active.composerAttachments.filterNot { it.id == id }))
    }

    private val groupFileCache = object : android.util.LruCache<String, GroupAttachmentFile>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: GroupAttachmentFile) = value.bytes.size.coerceAtLeast(1)
    }

    /** A received room file (cached, so scrolling an image back into view doesn't re-download it). */
    suspend fun fetchGroupAttachment(eventId: String, attachment: GroupAttachment): GroupAttachmentFile {
        val roomId = uiState.activeGroup?.room?.roomId ?: error("No open room")
        val key = "$roomId/$eventId/${attachment.attachmentId}"
        groupFileCache.get(key)?.let { return it }
        val repo = repository ?: error("Not connected")
        return repo.downloadGroupAttachment(roomId, eventId, attachment.attachmentId).also { groupFileCache.put(key, it) }
    }

    /** Tap on a file card: download, then hand it to whatever app opens that type. */
    fun openGroupAttachment(eventId: String, attachment: GroupAttachment) {
        viewModelScope.launch {
            runCatching {
                val file = fetchGroupAttachment(eventId, attachment)
                val app = getApplication<Application>()
                val target = withContext(Dispatchers.IO) {
                    com.nousresearch.hermesmobile.features.MobileFiles.target(app, file.name).also { it.writeBytes(file.bytes) }
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", target)
                val view = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, file.mime)
                    clipData = android.content.ClipData.newRawUri("Hermes file", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(Intent.createChooser(view, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { uiState = uiState.copy(error = it.message ?: "Could not open file") }
        }
    }

    fun setGroupReplyThread(threadId: String?) {
        val active = uiState.activeGroup ?: return
        uiState = uiState.copy(activeGroup = active.copy(replyThreadId = threadId?.takeIf { it.isNotBlank() }))
    }

    fun renameGroup(name: String) {
        val repo = repository ?: return
        val active = uiState.activeGroup ?: return
        val value = name.trim()
        if (value.isBlank()) return
        viewModelScope.launch {
            uiState = uiState.copy(groupActionBusy = true)
            runCatching { repo.renameGroup(active.room.roomId, value) }
                .onSuccess { room ->
                    val current = uiState.activeGroup
                    uiState = uiState.copy(
                        activeGroup = current?.takeIf { it.room.roomId == room.roomId }?.copy(room = room),
                        groupRooms = uiState.groupRooms.map { if (it.roomId == room.roomId) room else it },
                        groupActionBusy = false,
                        snackbar = string(R.string.i18n_vm_group_renamed)
                    )
                }
                .onFailure { uiState = uiState.copy(groupActionBusy = false, error = it.message) }
        }
    }

    fun stopGroup() {
        val repo = repository ?: return
        val active = uiState.activeGroup ?: return
        viewModelScope.launch {
            uiState = uiState.copy(groupActionBusy = true)
            runCatching { repo.stopGroup(active.room.roomId) }
                .onSuccess { uiState = uiState.copy(groupActionBusy = false, snackbar = string(R.string.i18n_vm_group_stopped)) }
                .onFailure { uiState = uiState.copy(groupActionBusy = false, error = it.message) }
        }
    }

    fun retryGroupAction(action: GroupPendingAction) {
        val repo = repository ?: return
        val active = uiState.activeGroup ?: return
        if (action.taskId.isBlank()) return
        viewModelScope.launch {
            uiState = uiState.copy(groupActionBusy = true)
            runCatching { repo.retryGroupTask(active.room.roomId, action.taskId) }
                .onSuccess { uiState = uiState.copy(groupActionBusy = false, snackbar = string(R.string.i18n_vm_retry_requested)) }
                .onFailure { uiState = uiState.copy(groupActionBusy = false, error = it.message) }
        }
    }

    /** When this phone first saw each waiting channel approval: an answered card is placed in the transcript by it. */
    private val roomApprovalSeen = LinkedHashMap<String, Long>()

    private fun noteRoomApprovals(roomId: String, actions: List<GroupPendingAction>) {
        val now = System.currentTimeMillis()
        actions.filter { it.kind == "approval" }.forEach { roomApprovalSeen.getOrPut("$roomId|" + com.nousresearch.hermesmobile.data.ChannelView.approvalKey(it)) { now } }
        while (roomApprovalSeen.size > 200) roomApprovalSeen.remove(roomApprovalSeen.keys.first())
    }

    fun approveGroupAction(action: GroupPendingAction, choice: String) {
        val repo = repository ?: return
        val active = uiState.activeGroup ?: return
        val roomId = active.room.roomId
        viewModelScope.launch {
            uiState = uiState.copy(groupActionBusy = true)
            runCatching { repo.approveGroupTask(roomId, action, choice) }
                .onSuccess {
                    // Recorded only once the server took the answer, so the collapsed card never claims an answer that failed.
                    val now = System.currentTimeMillis()
                    val key = com.nousresearch.hermesmobile.data.ChannelView.approvalKey(action)
                    val card = com.nousresearch.hermesmobile.data.ChannelView.card(action, roomApprovalSeen["$roomId|$key"] ?: now)
                        // Without Hermes' request id, each answer is its own record: never merged with an earlier one.
                        .let { if (action.requestId.isBlank()) it.copy(requestId = "$key@$now") else it }
                    val current = uiState.activeGroup?.takeIf { it.room.roomId == roomId }
                    val base = current?.approvalCards ?: approvalStore.load(com.nousresearch.hermesmobile.data.ChannelView.STORE_PROFILE, roomId)
                    val cards = com.nousresearch.hermesmobile.data.ApprovalCards.resolve(
                        com.nousresearch.hermesmobile.data.ApprovalCards.upsert(base, card), card.requestId, choice, now
                    )
                    approvalStore.save(com.nousresearch.hermesmobile.data.ChannelView.STORE_PROFILE, roomId, cards)
                    uiState = uiState.copy(
                        groupActionBusy = false,
                        activeGroup = current?.copy(approvalCards = cards) ?: uiState.activeGroup,
                        snackbar = string(if (choice == "once") R.string.i18n_vm_approved_once else R.string.i18n_vm_denied)
                    )
                }
                .onFailure { uiState = uiState.copy(groupActionBusy = false, error = it.message) }
        }
    }

    fun disbandGroup() {
        val repo = repository ?: return
        val active = uiState.activeGroup ?: return
        viewModelScope.launch {
            uiState = uiState.copy(groupActionBusy = true)
            runCatching { repo.disbandGroup(active.room.roomId) }
                .onSuccess {
                    groupGeneration += 1
                    groupPollingJob?.cancel()
                    uiState = uiState.copy(
                        activeGroup = null,
                        groupRooms = uiState.groupRooms.filterNot { it.roomId == active.room.roomId },
                        groupActionBusy = false,
                        snackbar = string(R.string.i18n_vm_group_deleted)
                    )
                }
                .onFailure { uiState = uiState.copy(groupActionBusy = false, error = it.message) }
        }
    }


    fun refreshSessions() {
        val repo = repository ?: return
        viewModelScope.launch {
            runCatching { repo.rest.sessionsPage("all", limit = SESSION_PAGE_SIZE, offset = 0, includeArchived = uiState.includeArchivedSessions) }
                .onSuccess { page ->
                    if (repository !== repo) return@onSuccess
                    uiState = uiState.copy(
                        sessions = page.sessions,
                        sessionsHasMore = page.hasMore,
                        sessionsLoadingMore = false
                    )
                }
                .onFailure { if (repository === repo) uiState = uiState.copy(sessionsLoadingMore = false, error = it.message) }
        }
    }

    fun loadMoreSessions() {
        val repo = repository ?: return
        if (!uiState.sessionsHasMore || uiState.sessionsLoadingMore || uiState.sessionSearchQuery.isNotBlank()) return
        val offset = uiState.sessions.size
        uiState = uiState.copy(sessionsLoadingMore = true)
        viewModelScope.launch {
            runCatching { repo.rest.sessionsPage("all", limit = SESSION_PAGE_SIZE, offset = offset, includeArchived = uiState.includeArchivedSessions) }
                .onSuccess { page ->
                    if (repository !== repo) return@onSuccess
                    val merged = (uiState.sessions + page.sessions).distinctBy { "${it.profile}:${it.id}" }
                    uiState = uiState.copy(
                        sessions = merged,
                        sessionsHasMore = page.hasMore,
                        sessionsLoadingMore = false
                    )
                }
                .onFailure { if (repository === repo) uiState = uiState.copy(sessionsLoadingMore = false, error = it.message) }
        }
    }

    /** The server's full-text session search, across every profile for "all". */
    private suspend fun findSessions(repo: HermesRepository, query: String, profile: String, conversationOnly: Boolean = false): List<HermesSession> =
        if (profile == "all") {
            coroutineScope {
                uiState.profiles.map { candidate ->
                    async { runCatching { repo.rest.searchSessions(query, candidate.name, conversationOnly) }.getOrDefault(emptyList()) }
                }.map { it.await() }.flatten()
                    .distinctBy { "${it.profile}:${it.id}" }
                    .sortedByDescending { it.lastActive }
            }
        } else {
            repo.rest.searchSessions(query, profile, conversationOnly)
        }

    /** The search palette's server hits: every profile, without touching the Chats list's own search. */
    suspend fun paletteSessionSearch(query: String): List<HermesSession> {
        val repo = repository ?: return emptyList()
        return runCatching { findSessions(repo, query.trim(), "all", conversationOnly = true) }.getOrDefault(emptyList())
            .filterNot { it.hidden || it.archived || it.isInternalRun || it.isRoutineRun }
    }

    fun searchSessions(query: String) {
        val trimmed = query.trim()
        uiState = uiState.copy(sessionSearchQuery = query)
        sessionSearchJob?.cancel()
        val repo = repository ?: return
        val generation = ++searchGeneration
        if (trimmed.isBlank()) {
            uiState = uiState.copy(sessionSearchResults = emptyList(), sessionSearchLoading = false)
            return
        }

        uiState = uiState.copy(sessionSearchLoading = true)
        sessionSearchJob = viewModelScope.launch {
            delay(250)
            runCatching { findSessions(repo, trimmed, uiState.sessionProfileFilter) }.onSuccess { results ->
                    if (generation == searchGeneration && uiState.sessionSearchQuery.trim() == trimmed) {
                        val enriched = results.map { hit ->
                            uiState.sessions.firstOrNull { sameSession(it, hit) }?.let { loaded ->
                                loaded.copy(preview = hit.preview.ifBlank { loaded.preview })
                            } ?: hit
                        }
                        uiState = uiState.copy(sessionSearchResults = enriched, sessionSearchLoading = false)
                    }
                }
                .onFailure {
                    if (generation == searchGeneration) {
                        uiState = uiState.copy(sessionSearchLoading = false, error = it.message)
                    }
                }
        }
    }

    /**
     * Where a chat started from the side menu, Home or the button goes: the gateway's default profile. Not
     * [UiState.selectedProfile], which follows the last chat or bot opened, so a new chat would land in that bot.
     * An empty chat can still move to another profile from its intro.
     */
    private fun mainProfile(): String = uiState.profiles.firstOrNull { it.isDefault }?.name ?: "default"

    fun newChat(profile: String = mainProfile(), title: String = "") = newWorkspaceChat(profile, title, null)

    /** Opens a fresh chat with [prompt] waiting in the composer (the user reviews and sends it). */
    fun askHermes(prompt: String, profile: String = mainProfile()) = newWorkspaceChat(profile, "", null, draft = prompt)

    /** Downloads a server file named by a push notice (`MEDIA:` path) the way chat replies fetch theirs; returns its MIME type. */
    suspend fun downloadPushFile(profile: String, path: String, output: java.io.File, onProgress: (Long, Long) -> Unit = { _, _ -> }): String {
        val repo = repository ?: throw IllegalStateException(string(R.string.a23_not_connected))
        return repo.rest.downloadFile(profile, path, null, output, onProgress = onProgress)
    }

    /** Tapping a file notice: fetch the file(s) and open them (installer for an APK), with Toasts for start / failure. */
    private fun openPushFiles(event: JSONObject, paths: List<String>) {
        val app = getApplication<Application>()
        val profile = event.optString("profile")
        fun toast(text: String) = android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show()
        viewModelScope.launch {
            for (path in paths.take(3)) {
                val name = com.nousresearch.hermesmobile.push.PushMedia.name(path)
                toast("Downloading $name…")
                var shown = -1
                val err = com.nousresearch.hermesmobile.push.PushFileOpener.fetchAndOpen(app, path,
                    download = { p, out, prog -> downloadPushFile(profile, p, out, prog) },
                    onProgress = { f ->
                        val pct = if (f >= 0) (f * 100).toInt() / 25 * 25 else -1
                        if (pct > 0 && pct != shown && pct < 100) { shown = pct; viewModelScope.launch { toast("$name $pct%") } }
                    })
                if (err != null) toast(err)
            }
        }
    }

    /**
     * Runs a plugin slash command over the authenticated chat connection (`command.dispatch`), whose
     * output never enters the model's history. A session of [profile] binds it to that profile;
     * without one the gateway answers for its launch profile, which callers must verify.
     */
    suspend fun pluginCommand(profile: String, name: String, arg: String = ""): String {
        val repo = repository ?: throw IllegalStateException(string(R.string.a23_not_connected))
        if (pluginSessionsRepo !== repo) { pluginSessions.clear(); pluginSessionsRepo = repo }
        val active = uiState.activeChat?.takeIf { it.profile == profile }?.runtimeSessionId
        val runtime = active ?: pluginSessions[profile] ?: profileRuntimeSession(repo, profile)
        return try {
            repo.dispatchCommand(runtime.orEmpty(), profile, name, arg).output
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            // A cached runtime session may have been reaped by the gateway: bind a fresh one once.
            if (active != null || runtime == null) throw e
            pluginSessions.remove(profile)
            repo.dispatchCommand(profileRuntimeSession(repo, profile).orEmpty(), profile, name, arg).output
        }
    }

    private val PLUGIN_COMMAND_SURFACES = setOf("", "mobile", "desktop", "tui", "cli", "api_server", "local")
    private val pluginSessions = mutableMapOf<String, String>()
    private var pluginSessionsRepo: HermesRepository? = null

    /**
     * A runtime session bound to [profile], so profile-scoped plugin commands answer for it without the user
     * opening a chat there: resumes that profile's most recent conversation (no new chat is created).
     */
    private suspend fun profileRuntimeSession(repo: HermesRepository, profile: String): String? {
        // Only an app/Desktop/terminal conversation: plugins refuse secret-bearing commands in messaging
        // channels (Telegram…, cron deliveries), where the reply would be posted to a chat.
        fun usable(source: String) = source.trim().lowercase() in PLUGIN_COMMAND_SURFACES
        val stored = uiState.sessions.firstOrNull { it.profile == profile && usable(it.source) }
            ?: runCatching { repo.rest.sessionsPage(profile, limit = 20, offset = 0, includeArchived = true).sessions.firstOrNull { usable(it.source) } }.getOrNull()
            ?: return null
        val runtime = runCatching { repo.resumeSession(stored.id, profile, stored.title, stored.source).runtimeSessionId }.getOrNull()
        if (runtime != null) pluginSessions[profile] = runtime
        return runtime
    }

    fun newWorkspaceChat(profile: String, title: String, cwd: String?, draft: String = "") {
        val repo = repository ?: return
        rememberChatOrigin()
        handOffQueue()
        persistCurrentComposerNow()
        val generation = navigate()
        resetStream()
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching { repo.createSession(profile, title.takeIf { it.isNotBlank() }, cwd = cwd) }
                .onSuccess { chat ->
                    if (generation == navigationGeneration) {
                        resetStream(chat.streamingText)
                        uiState = uiState.copy(
                            // Switch only now: switching first showed the Chats list while the chat loaded.
                            section = MainSection.CHAT,
                            activeChat = chat.copy(streamingText = ""),
                            sessionUsage = null,
                            loading = false,
                            tools = emptyList(),
                            selectedProfile = profile,
                            loadingOlderMessages = false
                        )
                        // The prefilled request wins over the (empty) saved composer of the brand-new chat.
                        loadChatEnhancements(chat, draft)
                    }
                }
                .onFailure {
                    if (generation == navigationGeneration) uiState = uiState.copy(loading = false, error = it.message)
                }
        }
    }

    var notificationInboxRequested by mutableStateOf(false)

    fun openNotification(event: JSONObject) {
        val files = com.nousresearch.hermesmobile.push.PushMedia.paths(event.optString("body"))
        // A notice that carries a file opens the file; the Notifications inbox keeps its card as the retry.
        if (files.isNotEmpty()) { openPushFiles(event, files); return }
        val connection = event.optString("connection")
        val profile = event.optString("profile")
        val sid = event.optString("session_id").takeUnless { it.isBlank() || it == "null" }
        if (uiState.connections.none { it.id == connection }) return
        if (uiState.activeConnectionId != connection) switchConnection(connection)
        viewModelScope.launch {
            repeat(60) {
                if (uiState.activeConnectionId != connection) return@launch
                if (uiState.connectionState == GatewayConnectionState.CONNECTED && uiState.profiles.any { it.name == profile }) {
                    // Room notices (plugin "room-push") carry session_id "room:<room id>": open that group chat.
                    // A routine notice lands on its message, not just in the chat or room (cleared once used).
                    val routine = com.nousresearch.hermesmobile.data.RoutinePosts.livesInChat(event.optString("event_type"), sid.orEmpty())
                    val body = com.nousresearch.hermesmobile.push.PushMedia.text(com.nousresearch.hermesmobile.push.CronWrapper.strip(event.optString("body")))
                    if (sid != null && sid.startsWith("room:")) {
                        if (routine) com.nousresearch.hermesmobile.ui.screens.PushAnchor.set(room = true, text = body)
                        openRoomNotification(sid.removePrefix("room:")); return@launch
                    }
                    if (sid != null && routine) com.nousresearch.hermesmobile.ui.screens.PushAnchor.set(
                        room = false, text = com.nousresearch.hermesmobile.data.RoutinePosts.anchorLine(body))
                    if (sid != null) openSession(HermesSession(id = sid, profile = profile, title = "Hermes"))
                    else {
                        // No chat named (cron deliveries): that bot's canonical Bot Chat, never the notifications page.
                        val bot = uiState.profiles.firstOrNull { it.name == profile }
                        if (bot != null) openBot(bot) else selectProfile(profile)
                    }
                    return@launch
                }
                kotlinx.coroutines.delay(500)
            }
        }
    }

    private fun openRoomNotification(roomId: String) {
        val repo = repository ?: return
        switchSection(MainSection.BOTS)
        viewModelScope.launch {
            val room = uiState.groupRooms.firstOrNull { it.roomId == roomId }
                ?: runCatching { repo.groupRooms() }.getOrNull()?.firstOrNull { it.roomId == roomId }
            if (room != null) openGroup(room)
        }
    }

    /**
     * Where the user is, for the activity's saved state. A background process kill restores it
     * ([restoreNavigation]); a cold start (no saved state) opens on Home instead.
     */
    private var activityAttached = false

    /** True the first time an activity binds this ViewModel, i.e. it was just created, not retained. */
    fun attachActivity(): Boolean = !activityAttached.also { activityAttached = true }

    fun navigationState(): android.os.Bundle = android.os.Bundle().apply {
        putString(NAV_SECTION, uiState.section.name)
        uiState.activeChat?.let { chat ->
            putString(NAV_SESSION, chat.storedSessionId)
            putString(NAV_PROFILE, chat.profile)
            putString(NAV_TITLE, chat.title)
            putString(NAV_SOURCE, chat.source)
        }
    }

    fun restoreNavigation(state: android.os.Bundle?) {
        state ?: return
        val section = state.getString(NAV_SECTION)?.let { name -> MainSection.entries.firstOrNull { it.name == name } } ?: return
        val sessionId = state.getString(NAV_SESSION)?.takeIf { it.isNotBlank() }
        val profile = state.getString(NAV_PROFILE).orEmpty().ifBlank { "default" }
        uiState = uiState.copy(section = section)
        viewModelScope.launch {
            // The saved connection reconnects on its own; reopen the page once it is live, unless the user moved on.
            repeat(60) {
                if (uiState.section != section || uiState.activeChat != null) return@launch
                // Kanban waits for its availability check: switching before it resolves would fall back to Home.
                if (uiState.connectionState == GatewayConnectionState.CONNECTED &&
                    (section != MainSection.KANBAN || uiState.kanbanAvailable) &&
                    (sessionId == null || uiState.profiles.any { it.name == profile })) {
                    if (sessionId != null && section == MainSection.CHAT) {
                        openSession(HermesSession(id = sessionId, profile = profile,
                            title = state.getString(NAV_TITLE).orEmpty(), source = state.getString(NAV_SOURCE).orEmpty()))
                    } else switchSection(section)
                    return@launch
                }
                delay(500)
            }
        }
    }

    fun openSession(session: HermesSession) {
        val repo = repository ?: return
        if (uiState.activeChat?.storedSessionId != session.id) {
            handOffQueue()
            persistCurrentComposerNow()
        }
        rememberChatOrigin()
        val generation = navigate()
        resetStream()
        beginChatOpen()
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching { openStoredChat(repo, session) }
                .onSuccess { chat ->
                    if (generation != navigationGeneration) return@onSuccess
                    if (!chat.running) com.nousresearch.hermesmobile.push.PushDelivery.clearTurns(getApplication(), chat.storedSessionId)
                    resetStream(chat.streamingText)
                    uiState = uiState.copy(
                        // Switch only now: switching first showed the Chats list while the chat loaded.
                        section = MainSection.CHAT,
                        activeChat = chat.copy(streamingText = ""),
                        sessionUsage = null,
                        loading = false,
                        tools = emptyList(),
                        selectedProfile = session.profile,
                        loadingOlderMessages = false,
                        // A read-only transcript has no composer: nothing typed for another chat carries over. Its
                        // waiting messages are the outbox's (loadChatEnhancements / the chat-change reconcile).
                        chatDraft = if (chat.readOnly) "" else uiState.chatDraft,
                        composerAttachments = if (chat.readOnly) emptyList() else uiState.composerAttachments
                    )
                    if (!chat.readOnly) loadChatEnhancements(chat)
                    runCatching {
                        repo.rest.patchSession(session.id, session.profile, JSONObject().put("unread", false))
                    }
                    updateSessionLocal(session.copy(unread = false))
                    markChatSeen(chat.storedSessionId)
                    reconcileChatChange() // the open is over (it may not have changed the screen)
                }
                .onFailure {
                    if (generation == navigationGeneration) { uiState = uiState.copy(loading = false, error = it.message); reconcileChatChange() }
                }
        }
    }

    /**
     * A Kanban worker's transcript opens read-only; the gateway's 4132 refusal of `session.resume` means the same
     * (an older app list, or a worker the source column missed), so that refusal falls back to the read-only open.
     */
    private suspend fun openStoredChat(repo: HermesRepository, session: HermesSession): ActiveChat {
        if (session.isKanbanWorker) return repo.readOnlySession(session.id, session.profile, session.title, session.source)
        return try {
            repo.resumeSession(session.id, session.profile, session.title, session.source)
        } catch (refused: com.nousresearch.hermesmobile.data.GatewayRpcException) {
            if (refused.code != KANBAN_RESUME_REFUSED) throw refused
            repo.readOnlySession(session.id, session.profile, session.title, session.source)
        }
    }

    /** True while the open chat is a Kanban worker's transcript: nothing sends to it or changes it. */
    private fun readOnlyActiveChat(): Boolean = uiState.activeChat?.readOnly == true

    fun openBot(profile: HermesProfile) = openBot(profile, talk = null)

    private fun openBot(profile: HermesProfile, talk: BotSend?) {
        val repo = repository ?: run { (talk as? BotSend.Voice)?.file?.delete(); return }
        rememberChatOrigin()
        // A navigation: a waiting note of an earlier open is dropped by the reconcile in navigate().
        val generation = navigate()
        val connection = uiState.activeConnectionId.orEmpty()
        // Held before the open starts, so even an open that fails at once settles (discards) it. It stays only while
        // the screen is still this one or shows this bot's chat (every reconcile checks), and only this open sends it.
        if (talk != null) pendingTalk.hold(profile.name, generation, connection, chatViewOf(uiState, connectionEpoch), talk)
        resetStream()
        beginChatOpen()
        viewModelScope.launch {
            uiState = uiState.copy(
                loading = true,
                error = null,
                selectedProfile = profile.name
            )
            val (claimKickoff, releaseKickoff) = kickoffClaims()
            runCatching { repo.openBotChat(profile, claimKickoff, releaseKickoff) }
                .onSuccess { chat ->
                    val current = generation == navigationGeneration && repository === repo
                    if (current) {
                        resetStream(chat.streamingText)
                        uiState = uiState.copy(
                            // Switch only now: switching first showed the Chats list while the chat loaded.
                            section = MainSection.CHAT,
                            activeChat = chat.copy(title = profile.label, streamingText = "", botChat = true),
                            sessionUsage = null,
                            loading = false,
                            tools = emptyList(),
                            loadingOlderMessages = false
                        )
                        loadChatEnhancements(chat.copy(title = profile.label))
                        markChatSeen(chat.storedSessionId)
                        reconcileChatChange() // the open is over (it may not have changed the screen)
                    }
                    // Only this very open, still current, on the same connection, sends the note it was started for.
                    pendingTalk.settle(generation, profile.name, connection, current && uiState.activeConnectionId.orEmpty() == connection)
                        ?.let { send ->
                            when (send) {
                                is BotSend.Voice -> sendChatVoiceNote(send.file, send.durationMs)
                                is BotSend.Text -> sendRoutineText(send)
                            }
                        }
                }
                .onFailure {
                    if (generation == navigationGeneration) { uiState = uiState.copy(loading = false, error = it.message); reconcileChatChange() }
                    pendingTalk.settle(generation, profile.name, connection, current = false)
                }
        }
    }

    /**
     * "Talk to …" on the bots page: the note goes into that bot's one chat, through the same path as a note recorded
     * in the chat (pending bubble, transcript, audio attachment), once the chat is open. It is bound to the open
     * started here: if anything else is opened first, or that open fails, the recording is discarded, never sent later.
     */
    fun talkToBot(profile: HermesProfile, file: java.io.File, durationMs: Long) = openBot(profile, talk = BotSend.Voice(file, durationMs))

    /**
     * A message tapped on a Routines card (YNAB answers, "Ask Ezra to fix"), sent once its bot's chat is open, through
     * the same outbox as the composer. [BotSend.Text.onSent] runs only when the outbox took it: a card marks its
     * answers as sent only then. Never sent if the open fails or anything else is opened first (the Talk-to slot).
     */
    private fun sendRoutineText(send: BotSend.Text) {
        val chat = uiState.activeChat
        if (repository == null || chat == null || chat.readOnly) return
        val entry = enqueueSend(chat, send.text, emptyList())
            ?: run { uiState = uiState.copy(snackbar = string(R.string.routines_not_sent)); return }
        send.onSent()
        if (!startIfHead(chat, entry)) uiState = uiState.copy(snackbar = queuedNotice(entry.chatKey))
    }

    fun loadOlderMessages() {
        val repo = repository ?: return
        val chat = uiState.activeChat ?: return
        if (!chat.hasOlderMessages || uiState.loadingOlderMessages) return

        uiState = uiState.copy(loadingOlderMessages = true)
        viewModelScope.launch {
            runCatching { repo.loadOlderMessages(chat) }
                .onSuccess { page ->
                    val current = uiState.activeChat
                    if (current?.storedSessionId != chat.storedSessionId) return@onSuccess
                    val merged = mergeMessagePages(page.messages, current.messages)
                    uiState = uiState.copy(
                        activeChat = current.copy(
                            messages = merged,
                            hasOlderMessages = page.hasOlder,
                            olderOffset = current.olderOffset + page.returned
                        ),
                        loadingOlderMessages = false
                    )
                }
                .onFailure { uiState = uiState.copy(loadingOlderMessages = false, error = it.message) }
        }
    }

    fun branchSession(session: HermesSession) {
        val repo = repository ?: return
        rememberChatOrigin()
        val generation = navigate()
        resetStream()
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null, section = MainSection.CHAT)
            runCatching { repo.branchSession(session) }
                .onSuccess { chat ->
                    if (generation != navigationGeneration) return@onSuccess
                    resetStream(chat.streamingText)
                    uiState = uiState.copy(
                        activeChat = chat.copy(streamingText = ""),
                        sessionUsage = null,
                        loading = false,
                        tools = emptyList(),
                        selectedProfile = session.profile
                    )
                    loadChatEnhancements(chat)
                    refreshSessions()
                }
                .onFailure {
                    if (generation == navigationGeneration) uiState = uiState.copy(loading = false, error = it.message)
                }
        }
    }

    fun compressActiveChat() {
        if (readOnlyActiveChat()) return
        val repo = repository ?: return
        val chat = uiState.activeChat ?: return
        if (chat.running) {
            uiState = uiState.copy(snackbar = string(R.string.i18n_vm_stop_before_compress))
            return
        }
        val generation = navigationGeneration
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching { repo.compressSession(chat) }
                .onSuccess { compressed ->
                    if (generation != navigationGeneration || uiState.activeChat?.storedSessionId != chat.storedSessionId) {
                        return@onSuccess
                    }
                    resetStream(compressed.streamingText)
                    val oldKey = composerKey(chat)
                    uiState = uiState.copy(
                        activeChat = compressed.copy(streamingText = ""),
                        loading = false,
                        tools = emptyList(),
                        snackbar = string(R.string.i18n_vm_compressed)
                    )
                    // Compression may rotate the durable session id. The draft on screen and the chat's waiting
                    // messages follow it to the compressed session.
                    val newKey = composerKey(compressed)
                    outbox.rekey(oldKey, newKey, compressed.storedSessionId)
                    composerKeeper.rekey(oldKey, newKey, compressed.storedSessionId)
                    persistCurrentComposerNow()
                    refreshOutboxView()
                    refreshSessionMeta()
                    refreshSessions()
                }
                .onFailure {
                    if (generation == navigationGeneration) uiState = uiState.copy(loading = false, error = it.message)
                }
        }
    }

    /**
     * The bot chat's first message is sent from this phone, so its answer may notify as a prompt typed here would.
     * Claimed when the kickoff is about to be sent, released when nothing was sent (the repository reports which).
     */
    private fun kickoffClaims(): Pair<(String) -> Unit, (Boolean) -> Unit> {
        var session = ""
        val app = getApplication<Application>()
        return { storedId: String -> session = storedId; com.nousresearch.hermesmobile.push.PushDelivery.claimTurn(app, storedId) } to
            { sent: Boolean -> if (!sent) com.nousresearch.hermesmobile.push.PushDelivery.releaseTurn(app, session) }
    }

    fun createBot(name: String, title: String, description: String, cloneFrom: String? = null) {
        val repo = repository ?: return
        rememberChatOrigin()
        val generation = navigate()
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null)
            val (claimKickoff, releaseKickoff) = kickoffClaims()
            runCatching { repo.createBot(name, title, description, cloneFrom, claimKickoff, releaseKickoff) }
                .onSuccess { (profile, chat) ->
                    if (generation == navigationGeneration) {
                        resetStream(chat.streamingText)
                        uiState = uiState.copy(
                            loading = false,
                            snackbar = string(R.string.i18n_vm_bot_created, profile.label),
                            section = MainSection.CHAT,
                            selectedProfile = profile.name,
                            activeChat = chat.copy(title = profile.label, streamingText = "", botChat = true),
                            tools = emptyList(),
                            loadingOlderMessages = false
                        )
                        loadChatEnhancements(chat.copy(title = profile.label))
                    } else {
                        uiState = uiState.copy(loading = false, snackbar = string(R.string.i18n_vm_bot_created, profile.label))
                    }
                    refreshProfiles()
                    refreshSessions()
                }
                .onFailure {
                    if (generation == navigationGeneration) uiState = uiState.copy(loading = false, error = it.message)
                    else uiState = uiState.copy(loading = false)
                }
        }
    }

    fun editBot(profile: HermesProfile) {
        val repo = repository ?: return
        val generation = ++botEditorGeneration
        viewModelScope.launch {
            uiState = uiState.copy(
                botEditorLoadingProfile = profile.name,
                botEditor = null,
                pendingBotModelSave = null,
                error = null
            )
            runCatching {
                val fresh = runCatching { repo.rpcProfiles().firstOrNull { it.name == profile.name } }.getOrNull() ?: profile
                repo.loadBotProfileConfig(fresh)
            }.onSuccess { config ->
                if (generation == botEditorGeneration) {
                    config.avatarDataUrl?.let { cacheAvatar(config.profile.name, it) }
                    if (config.avatarDataUrl == null && !config.profile.hasAvatar) dropAvatarCache(config.profile.name, markMissing = true)
                    uiState = uiState.copy(botEditorLoadingProfile = null, botEditor = config)
                }
            }.onFailure {
                if (generation == botEditorGeneration) {
                    uiState = uiState.copy(botEditorLoadingProfile = null, error = it.message)
                }
            }
        }
    }

    private var botDetailsGeneration = 0L

    /**
     * The bot chat's header: Bot details over that chat (P4). Not a navigation — the chat stays open behind it, as with
     * Search — but the chat is no longer visible, so the uiState setter reconciles (a waiting Talk note is dropped,
     * waiting approval cards go to the dialog and come back when details closes). Loads the Library; routines and board
     * cards come from the lists the app already keeps, refreshed here.
     */
    fun openBotDetails(profile: HermesProfile) {
        val chat = uiState.activeChat ?: return
        if (uiState.section != MainSection.CHAT || chat.profile != profile.name ||
            com.nousresearch.hermesmobile.ui.screens.botChatProfile(chat, uiState.profiles) == null) return
        val repo = repository ?: return
        val generation = ++botDetailsGeneration
        uiState = uiState.copy(botDetails = com.nousresearch.hermesmobile.data.BotDetailsState(profile.name))
        refreshCron()
        if (uiState.kanbanAvailable) refreshKanban()
        viewModelScope.launch {
            runCatching {
                val first = repo.rest.sessionMessagesPage(chat.storedSessionId, chat.profile, limit = 200, offset = 0, order = "latest")
                val older = if (first.hasOlder) runCatching {
                    repo.rest.sessionMessagesPage(chat.storedSessionId, chat.profile, limit = 200, offset = first.returned, order = "latest").messages
                }.getOrDefault(emptyList()) else emptyList()
                // What the chat already holds (live rows included) counts too.
                com.nousresearch.hermesmobile.data.BotDetails.library(first.messages + older + chat.messages)
            }.onSuccess { items ->
                val open = uiState.botDetails
                if (generation == botDetailsGeneration && repository === repo && open?.profile == profile.name) {
                    uiState = uiState.copy(botDetails = open.copy(library = items, libraryError = null))
                }
            }.onFailure { t ->
                val open = uiState.botDetails
                if (generation == botDetailsGeneration && repository === repo && open?.profile == profile.name) {
                    uiState = uiState.copy(botDetails = open.copy(library = emptyList(), libraryError = t.message))
                }
            }
        }
    }

    /** Back from Bot details: the bot's chat shows again (its waiting approvals come back as cards). */
    fun closeBotDetails() {
        botDetailsGeneration += 1
        if (uiState.botDetails != null) uiState = uiState.copy(botDetails = null)
    }

    /**
     * "Start fresh with <bot>…" (Bot details). Hermes Bot Mode never resets a bot's one chat — Desktop turns /new in it
     * into /compact — so this compacts it: a fresh working context in the same chat, memory and routines kept. Back on
     * the chat first, so the result shows where it happened.
     */
    fun startFreshWithBot() {
        closeBotDetails()
        compressActiveChat()
    }

    /** Pin / unpin from the Agents list. Saved on the gateway (ui_meta), so it syncs across devices. */
    fun setBotPinned(profile: HermesProfile, pinned: Boolean) {
        val repo = repository ?: return
        viewModelScope.launch {
            runCatching { repo.setBotPinned(profile.name, pinned) }
                .onSuccess { result ->
                    if (result.uiMetaConflict || result.applied.any { !it.value }) {
                        uiState = uiState.copy(error = string(R.string.i18n_vm_bot_conflict))
                    }
                    refreshProfiles(then = ::refreshBotRoster)
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun closeBotEditor() {
        botEditorGeneration += 1
        uiState = uiState.copy(
            botEditor = null,
            botEditorLoadingProfile = null,
            botEditorSaving = false,
            pendingBotModelSave = null
        )
    }

    fun saveBotEditor(updated: BotProfileConfig) {
        val repo = repository ?: return
        val original = uiState.botEditor ?: return
        if (original.profile.name != updated.profile.name || uiState.botEditorSaving) return
        viewModelScope.launch {
            uiState = uiState.copy(botEditorSaving = true, error = null)
            runCatching { repo.saveBotProfileConfig(original, updated) }
                .onSuccess { result ->
                    when {
                        result.uiMetaConflict -> {
                            val freshProfile = runCatching { repo.rpcProfiles().firstOrNull { it.name == original.profile.name } }.getOrNull()
                            val fresh = freshProfile?.let { runCatching { repo.loadBotProfileConfig(it) }.getOrNull() }
                            uiState = uiState.copy(
                                botEditorSaving = false,
                                botEditor = fresh ?: original,
                                error = string(R.string.i18n_vm_bot_conflict)
                            )
                        }
                        result.confirmRequired -> {
                            // profiles.configure may already have committed SOUL/capabilities/ui_meta
                            // before the model guard asks for confirmation. Refresh the editor base so
                            // cancelling or confirming never retries those writes with a stale CAS revision.
                            val freshProfile = runCatching {
                                repo.rpcProfiles().firstOrNull { it.name == original.profile.name }
                            }.getOrNull()
                            val fresh = freshProfile?.let { runCatching { repo.loadBotProfileConfig(it) }.getOrNull() }
                                ?: original
                            if (fresh.avatarDataUrl.isNullOrBlank()) {
                                dropAvatarCache(fresh.profile.name, markMissing = true)
                            } else {
                                cacheAvatar(fresh.profile.name, fresh.avatarDataUrl)
                            }
                            uiState = uiState.copy(
                                botEditorSaving = false,
                                botEditor = fresh,
                                pendingBotModelSave = PendingBotModelSave(
                                    original = fresh,
                                    updated = fresh.copy(provider = updated.provider, model = updated.model),
                                    message = result.confirmMessage.ifBlank { "Hermes requires confirmation before switching to this model." }
                                )
                            )
                        }
                        result.applied.any { !it.value } -> {
                            val failed = result.applied.filterValues { !it }.keys.joinToString()
                            uiState = uiState.copy(botEditorSaving = false, error = string(R.string.i18n_vm_bot_sections_failed, failed))
                        }
                        else -> {
                            if (updated.avatarDataUrl.isNullOrBlank()) {
                                dropAvatarCache(updated.profile.name, markMissing = true)
                            } else {
                                cacheAvatar(updated.profile.name, updated.avatarDataUrl)
                            }
                            uiState = uiState.copy(
                                botEditor = null,
                                botEditorSaving = false,
                                pendingBotModelSave = null,
                                snackbar = string(R.string.i18n_vm_bot_updated, updated.title.ifBlank { updated.profile.name })
                            )
                            refreshProfiles()
                        }
                    }
                }
                .onFailure { uiState = uiState.copy(botEditorSaving = false, error = it.message) }
        }
    }

    fun confirmBotModelSwitch() {
        val repo = repository ?: return
        val pending = uiState.pendingBotModelSave ?: return
        viewModelScope.launch {
            uiState = uiState.copy(botEditorSaving = true, error = null)
            runCatching {
                repo.confirmBotModelSwitch(
                    profile = pending.original.profile.name,
                    provider = pending.updated.provider,
                    model = pending.updated.model
                )
            }
                .onSuccess { result ->
                    if (result.uiMetaConflict) {
                        uiState = uiState.copy(
                            botEditorSaving = false,
                            pendingBotModelSave = null,
                            error = string(R.string.i18n_vm_bot_conflict_confirm)
                        )
                    } else if (result.applied.any { !it.value }) {
                        uiState = uiState.copy(
                            botEditorSaving = false,
                            pendingBotModelSave = null,
                            error = string(R.string.i18n_vm_bot_rejected)
                        )
                    } else {
                        uiState = uiState.copy(
                            botEditor = null,
                            botEditorSaving = false,
                            pendingBotModelSave = null,
                            snackbar = string(R.string.i18n_vm_bot_model_updated)
                        )
                        refreshProfiles()
                    }
                }
                .onFailure {
                    uiState = uiState.copy(botEditorSaving = false, pendingBotModelSave = null, error = it.message)
                }
        }
    }

    fun cancelBotModelSwitch() {
        uiState = uiState.copy(pendingBotModelSave = null, botEditorSaving = false)
    }

    fun deleteBot(profile: HermesProfile) {
        val repo = repository ?: return
        viewModelScope.launch {
            uiState = uiState.copy(loading = true, error = null)
            runCatching { repo.deleteBot(profile) }
                .onSuccess {
                    if (uiState.activeChat?.profile == profile.name) closeActiveChat()
                    uiState = uiState.copy(
                        loading = false,
                        botEditor = null,
                        snackbar = string(R.string.i18n_vm_bot_deleted, profile.label)
                    )
                    refreshProfiles()
                    refreshSessions()
                }
                .onFailure { uiState = uiState.copy(loading = false, error = it.message) }
        }
    }

    fun newBotSideChat(profile: HermesProfile) {
        newChat(profile.name)
    }

    fun sendMessage(text: String) = sendMessage(text, deepConfirmed = false)

    private fun sendMessage(text: String, deepConfirmed: Boolean) {
        if (readOnlyActiveChat()) return
        val chat = uiState.activeChat ?: return
        val prompt = text.trim()
        val attachments = uiState.composerAttachments
        if (prompt.isBlank() && attachments.isEmpty()) return
        chat.editing?.let { editing ->
            if (chat.running) {
                uiState = uiState.copy(snackbar = string(R.string.i18n_edit_busy))
                return
            }
            // An edit rewinds the chat: never behind messages still waiting to go out (they would land past the cut).
            if (outbox.hasWaiting(composerKey(chat))) {
                uiState = uiState.copy(snackbar = string(R.string.queue_edit_waits))
                return
            }
            // Removing later turns is asked first, as Desktop's restore confirm does.
            if (editing.laterTurns > 0 && !deepConfirmed) {
                uiState = uiState.copy(activeChat = chat.copy(editing = editing.copy(confirming = true)))
                return
            }
            val edited = chat.copy(editing = null)
            // In the outbox (on disk) before the composer lets go of it.
            val entry = enqueueSend(edited, prompt, attachments, rewind = editing, confirmDeep = deepConfirmed) ?: return
            uiState = uiState.copy(chatDraft = "", composerAttachments = emptyList(), activeChat = edited)
            persistComposerSoon(immediate = true)
            startIfHead(edited, entry)
            return
        }
        if (attachments.isEmpty() && prompt.startsWith("/") && prompt.length > 1) {
            runSlashCommand(chat, prompt)
            return
        }

        // In the outbox (on disk) before the composer lets go of it; then out at once if nothing is ahead of it.
        val entry = enqueueSend(chat, prompt, attachments) ?: return
        uiState = uiState.copy(chatDraft = "", composerAttachments = emptyList())
        persistComposerSoon(immediate = true)
        if (!startIfHead(chat, entry)) uiState = uiState.copy(snackbar = queuedNotice(entry.chatKey))
    }

    /**
     * Every message you send starts here (Tzvi 2026-11-15, Shomer t_478c28f5): the composer, an edit, a message queued
     * while a turn runs, a slash command's message, a voice note, a live call's spoken turn. It is written to the
     * chat's outbox, on disk, before anything sends it, and stays there until the gateway confirms it. Null: it could
     * not be written (nothing was sent; the caller keeps it where it was).
     */
    private fun enqueueSend(
        chat: ActiveChat,
        prompt: String,
        attachments: List<ComposerAttachment>,
        rewind: EditingTurn? = null,
        confirmDeep: Boolean = false,
        direct: Boolean = false,
        voiceTurn: Boolean = false,
        interrupted: Boolean = false,
        voiceContext: String? = null
    ): com.nousresearch.hermesmobile.data.OutboxEntry? {
        if (chat.readOnly) return null
        return runCatching {
            outbox.enqueue(
                composerKey(chat), chat.storedSessionId, chat.profile, prompt, attachments,
                direct = direct, voiceTurn = voiceTurn, interrupted = interrupted, voiceContext = voiceContext,
                edit = rewind?.let {
                    com.nousresearch.hermesmobile.data.OutboxEdit(it.key, it.rowId, it.ordinal, it.laterTurns, confirmDeep)
                }
            )
        }.onFailure { uiState = uiState.copy(error = it.message) }.getOrNull()
    }

    /**
     * Sends [entry] now if it is its chat's head and may go (the chat idle, or a call's turn); otherwise it waits in
     * order, and an idle chat drains what is ahead of it. True: it is going out.
     */
    private fun startIfHead(chat: ActiveChat, entry: com.nousresearch.hermesmobile.data.OutboxEntry): Boolean {
        if (outbox.next(entry.chatKey, idle = !chat.running)?.id == entry.id) {
            sendEntry(chat, entry, fromQueue = false)
            return outbox.get(entry.id)?.state != com.nousresearch.hermesmobile.data.Outbox.QUEUED
        }
        if (!chat.running) drainQueuedPromptSoon(chat.runtimeSessionId)
        return false
    }

    /**
     * Sends one outbox entry of the chat on screen: claims it (only the head; exactly one sender), shows its bubble,
     * and delivers it. Only the gateway's answer removes it; a refusal keeps it (busy, not sent, not sure it sent) in
     * the outbox, whatever the screen does meanwhile, and a cancelled send settles itself there.
     */
    private fun sendEntry(chat: ActiveChat, entry: com.nousresearch.hermesmobile.data.OutboxEntry, fromQueue: Boolean) {
        if (chat.readOnly) return
        val repo = repository ?: return
        // Claimed on disk (only the head, exactly one sender); a disk that refuses it sends nothing.
        val claimed = runCatching { outbox.claim(entry.id) }.onFailure { uiState = uiState.copy(error = it.message) }.getOrNull() ?: return
        val prompt = claimed.text
        val attachments = claimed.attachments
        val rewind = claimed.edit?.turn()
        val optimisticTimestamp = System.currentTimeMillis() / 1000
        // Only your words: a bubble with nothing typed shows its attachments alone, as in Desktop.
        val optimistic = ChatMessage(
            role = "user",
            content = prompt,
            attachments = attachments.map { it.name },
            live = true,
            timestamp = optimisticTimestamp,
            outboxId = claimed.id
        )
        // An edit drops the edited turn and everything after it before running again.
        val kept = rewind?.let { edit -> chat.messages.indexOfFirst { it.stableKey == edit.key }.takeIf { it >= 0 } }
            ?.let { chat.messages.take(it) } ?: chat.messages
        uiState = uiState.copy(
            activeChat = chat.copy(messages = kept + optimistic, running = true),
            error = null,
            liveStatuses = if (attachments.isEmpty()) uiState.liveStatuses else listOf(
                LiveTaskStatus("attachments", "Preparing attachments", "0/${attachments.size}")
            ) + uiState.liveStatuses.filterNot { it.id == "attachments" }
        )

        // Claimed before sending: a short turn can end, and its notice arrive, before prompt.submit answers.
        // Its answer may then notify even with "only my prompts" on.
        com.nousresearch.hermesmobile.push.PushDelivery.claimTurn(getApplication(), chat.storedSessionId)
        // ATOMIC: even a scope cancelled right now runs the delivery's first steps, so the claim is always settled.
        viewModelScope.launch(start = CoroutineStart.ATOMIC) {
            val delivered = deliverEntry(repo, chat, claimed, queued = fromQueue, reapplyModelPin = true) { done ->
                val current = uiState.activeChat
                if (current?.runtimeSessionId == chat.runtimeSessionId) {
                    uiState = uiState.copy(
                        liveStatuses = uiState.liveStatuses.map {
                            if (it.id == "attachments") it.copy(detail = "$done/${attachments.size}") else it
                        }
                    )
                }
            }
            delivered.onSuccess { (result, shown) ->
                // A steer joins a turn already running instead of starting one: it waits for no answer of its own.
                if (result.status == "steered") com.nousresearch.hermesmobile.push.PushDelivery.releaseTurn(getApplication(), chat.storedSessionId)
                val current = uiState.activeChat
                if (current?.runtimeSessionId != chat.runtimeSessionId) return@onSuccess
                // The rewind re-inserted the kept turns under new row ids: take the history whole, not grafted.
                if (rewind != null) refreshActiveTailSoon(chat.storedSessionId, chat.profile, replace = true)
                val rebound = current.messages.map {
                    if (it.outboxId == claimed.id) it.copy(rowId = result.userRowId ?: it.rowId, refs = shown.ifEmpty { it.refs }, outboxId = null) else it
                }
                val notice = when (result.status) {
                    "queued" -> "Message queued by Hermes"
                    "steered" -> "Message applied to current turn"
                    "redirected" -> "Turn redirected"
                    else -> null
                }
                uiState = uiState.copy(
                    activeChat = current.copy(messages = rebound),
                    liveStatuses = uiState.liveStatuses.filterNot { it.id == "attachments" },
                    snackbar = notice
                )
            }.onFailure { t ->
                com.nousresearch.hermesmobile.push.PushDelivery.releaseTurn(getApplication(), chat.storedSessionId)
                // A call waiting for this turn's reply goes back to listening (the failure shows in the chat).
                if (claimed.voiceTurn || claimed.voiceContext != null) voiceEngine?.turns?.onVoiceSubmitFailed()
                // The outbox already keeps it (busy, not sent, not sure it sent) in the chat it was written in: here
                // only the screen is put back.
                val busy = outbox.get(claimed.id)?.state == com.nousresearch.hermesmobile.data.Outbox.BUSY
                val current = uiState.activeChat
                if (current?.runtimeSessionId == chat.runtimeSessionId) {
                    uiState = uiState.copy(
                        activeChat = current.copy(
                            // A failed edit puts the chat back as it was.
                            messages = if (rewind != null) chat.messages else current.messages.filterNot { it.outboxId == claimed.id },
                            running = false
                        ),
                        liveStatuses = uiState.liveStatuses.filterNot { it.id == "attachments" },
                        // A held message is explained by the line over the composer, not an error.
                        error = if (busy) uiState.error else t.message
                    )
                } else if (!busy) {
                    uiState = uiState.copy(snackbar = chat.title.takeIf { it.isNotBlank() }
                        ?.let { string(R.string.queue_kept_in_chat, it) } ?: string(R.string.queue_kept_in_chat_generic))
                }
                if (busy) {
                    uiState.activeChat?.takeIf { it.storedSessionId == chat.storedSessionId }?.let { retryHeldSoon(it.runtimeSessionId) }
                }
            }
        }
    }

    /**
     * Delivers one claimed outbox entry to [chat]'s session: (the model pin), the uploads, then prompt.submit, marking
     * the entry submitted on disk right before it. Returns the gateway's answer and where the attachments landed.
     */
    private suspend fun deliverEntry(
        repo: HermesRepository,
        chat: ActiveChat,
        entry: com.nousresearch.hermesmobile.data.OutboxEntry,
        queued: Boolean,
        reapplyModelPin: Boolean,
        onUploaded: (Int) -> Unit = {}
    ): Result<Pair<PromptSubmitResult, List<String>>> = outbox.deliver(
        entry.id,
        { (result, _): Pair<PromptSubmitResult, List<String>> ->
            com.nousresearch.hermesmobile.data.OutboxReceipt(result.status, result.admissionId)
        }
    ) { submitting ->
        if (reapplyModelPin) sessionModelPins[chat.runtimeSessionId]?.takeIf { it.ensureOnNextPrompt }?.let { pin ->
            val reapplied = repo.switchSessionModel(
                chat.runtimeSessionId, pin.profile, pin.provider, pin.model, pin.reasoning,
                confirmExpensive = true
            )
            if (reapplied.confirmRequired) error(
                reapplied.confirmMessage.ifBlank { "Hermes still requires confirmation for the selected model" }
            )
            sessionModelPins[chat.runtimeSessionId] = pin.copy(ensureOnNextPrompt = false)
        }
        val (wire, shown, images) = try {
            uploadPrompt(repo, chat, entry.text, entry.attachments, onUploaded)
        } catch (t: Throwable) {
            // A photo that went before another failed is queued on a legacy runtime: take it back now (Shomer
            // t_3d8c0eca). Not confirmed: the next prompt.submit there clears it first or does not go.
            releaseLegacyImagesAfter(repo, chat, t, submitted = false)
            throw t
        }
        var submitted = false
        val result = try {
            retryWhileSessionBusy(enabled = queued) {
                submitted = true   // before the disk mark: from here a failure may have gone, so nothing is taken back
                submitting()
                repo.submitPrompt(chat.runtimeSessionId, chat.profile, wire, entry.edit?.turn(), entry.edit?.confirmDeep == true,
                    queued = queued, voiceTurn = entry.voiceTurn, interrupted = entry.interrupted, voiceContext = entry.voiceContext,
                    images = images)
            }
        } catch (t: Throwable) {
            releaseLegacyImagesAfter(repo, chat, t, submitted)
            throw t
        }
        result to shown
    }

    /**
     * A send that did not go (not sent, or held busy to go again) takes back the photos it queued on a legacy runtime,
     * so none rides along with another message and sending it again queues no second copy. Not when it may have gone
     * (not sure it sent: the turn may have taken them; the next send's gate clears what is left), nor from a sender
     * being cancelled. Best effort: whatever stays is cleared by the next prompt.submit there, which refuses until it is.
     */
    private suspend fun releaseLegacyImagesAfter(repo: HermesRepository, chat: ActiveChat, t: Throwable, submitted: Boolean) {
        if (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == false) return
        if (com.nousresearch.hermesmobile.data.OwnerRefusal.holdFor(t, submitted) == QueuedPrompt.HOLD_UNCONFIRMED) return
        runCatching { repo.releaseLegacyImages(chat.runtimeSessionId, chat.profile) }
    }

    /**
     * Uploads the attachments to the chat's session and builds the text to send: Desktop's buildContextText, the refs
     * then your words (an image alone gets its standard question). Also returns where each attachment landed, so the
     * live bubble's chips open it before the history reloads, and the staged photos, which prompt.submit must name
     * (t_717f80b0: a gateway-served backend runs the turn without any photo it does not name). A photo the gateway did
     * not take throws here, before prompt.submit, so the message is kept and the error shown instead of going without it.
     */
    private suspend fun uploadPrompt(
        repo: HermesRepository,
        chat: ActiveChat,
        prompt: String,
        attachments: List<ComposerAttachment>,
        onUploaded: (Int) -> Unit = {}
    ): Triple<String, List<String>, List<com.nousresearch.hermesmobile.data.StagedImage>> {
        val photos = attachments.count { it.kind == "image" }
        require(photos <= com.nousresearch.hermesmobile.data.PromptImages.MAX_PER_TURN) {
            "At most ${com.nousresearch.hermesmobile.data.PromptImages.MAX_PER_TURN} photos per message"
        }
        val refs = mutableListOf<String>()
        val shown = mutableListOf<String>()
        val images = mutableListOf<com.nousresearch.hermesmobile.data.StagedImage>()
        attachments.forEachIndexed { index, item ->
            val bytes = withContext(Dispatchers.IO) { readAttachmentBytes(item) }
            when (item.kind) {
                "image" -> repo.attachImageBytes(chat.runtimeSessionId, chat.profile, item.name, bytes)
                    .let { images += it; shown += "@image:${it.path}" }
                // A PDF stays a file in the session, as in Desktop: tools can read it and its chip opens it.
                else -> repo.attachFileBytes(chat.runtimeSessionId, chat.profile, item.name, item.mimeType, bytes)
                    .takeIf { it.isNotBlank() }?.let { refs += it; shown += it }
            }
            onUploaded(index + 1)
        }
        val wireText = listOf(refs.joinToString("\n"), prompt).filter { it.isNotBlank() }.joinToString("\n\n")
            .ifBlank { if (attachments.any { it.kind == "image" }) "What do you see in this image?" else "Please inspect the attached files and respond to them." }
        return Triple(withBotMentionContext(wireText, chat.profile), shown, images)
    }

    /**
     * Leaving a chat (closing it, opening another, the app going to the background) hands its waiting messages to the
     * gateway. Sent with "queued", the gateway keeps each prompt durably and runs it after the turn, whether or not this
     * app is still connected: the app's own drain only runs while its chat is open.
     *
     * Through the same outbox as every send (Shomer t_478c28f5): each is claimed as its turn comes (only the head, so a
     * chat reopened meanwhile can never send it a second time), removed only on the gateway's receipt, and the first
     * that may not go (not sent, not sure it sent) stops the handoff, with everything after it kept in order.
     */
    private fun handOffQueue(): Job? {
        val chat = uiState.activeChat?.takeUnless { it.readOnly } ?: return null
        val key = composerKey(chat)
        val plan = outbox.handOffPlan(key).map { it.id }
        val repo = repository
        if (plan.isEmpty() || repo == null) return null
        val app = getApplication<Application>()
        val previous = queueHandoffJob
        return viewModelScope.launch {
            // One chat's handoff after another's, so leaving two chats in a row keeps each queue in order.
            previous?.join()
            for (id in plan) {
                val claimed = runCatching { outbox.claim(id) }.getOrNull() ?: break
                com.nousresearch.hermesmobile.push.PushDelivery.claimTurn(app, chat.storedSessionId)
                val sent = deliverEntry(repo, chat, claimed, queued = true, reapplyModelPin = false)
                if (sent.isSuccess) continue
                com.nousresearch.hermesmobile.push.PushDelivery.releaseTurn(app, chat.storedSessionId)
                // Kept in the outbox (busy goes again by itself when the chat is open; anything else waits for you).
                val busy = outbox.get(id)?.state == com.nousresearch.hermesmobile.data.Outbox.BUSY
                if (!busy) uiState = uiState.copy(error = sent.exceptionOrNull()?.message)
                uiState.activeChat?.takeIf { it.storedSessionId == chat.storedSessionId }?.let { retryHeldSoon(it.runtimeSessionId) }
                break
            }
            // The chat may have been opened again meanwhile, with messages waiting behind these: they go on now.
            uiState.activeChat?.takeIf { it.storedSessionId == chat.storedSessionId && !it.running }
                ?.let { drainQueuedPromptSoon(it.runtimeSessionId) }
        }.also { queueHandoffJob = it }
    }

    private fun readAttachmentBytes(item: ComposerAttachment): ByteArray {
        require(item.size <= MAX_ATTACHMENT_BYTES || item.size <= 0L) { "${item.name} is larger than 25 MB" }
        val uri = Uri.parse(item.uri)
        val stream = getApplication<Application>().contentResolver.openInputStream(uri)
            ?: error("Cannot read ${item.name}")
        stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                require(total <= MAX_ATTACHMENT_BYTES) { "${item.name} is larger than 25 MB" }
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    /**
     * The chat on screen sends its next outbox entry, if one may go: the head, queued or busy, the chat idle (or a
     * call's turn). Never past one going out, not sent, or not sure it sent (t_cde1eeab, Shomer t_8d113995).
     */
    private fun drainQueuedPrompt(expectedRuntimeId: String) {
        if (readOnlyActiveChat()) return
        val current = uiState.activeChat ?: return
        if (current.runtimeSessionId != expectedRuntimeId) return
        val next = outbox.next(composerKey(current), idle = !current.running) ?: return
        sendEntry(current, next, fromQueue = true)
    }

    private var heldRetryJob: Job? = null

    /**
     * A message refused while the gateway's turn runs is sent again by itself (t_cde1eeab): the gateway's own turn ends
     * without any event on this app's wire, so it is simply tried again every few seconds while its chat is open and
     * the app is in front, until it goes through (or comes back unconfirmed, which is never re-sent by itself).
     */
    private fun retryHeldSoon(runtimeId: String) {
        val stored = uiState.activeChat?.takeIf { it.runtimeSessionId == runtimeId }?.storedSessionId ?: return
        heldRetryJob?.cancel()
        heldRetryJob = viewModelScope.launch {
            while (true) {
                delay(com.nousresearch.hermesmobile.data.OwnerRefusal.RETRY_MS)
                // The same chat, even if it was resumed again meanwhile (a new runtime id).
                val chat = uiState.activeChat ?: return@launch
                if (chat.storedSessionId != stored) return@launch
                val head = outbox.entries(composerKey(chat)).firstOrNull() ?: return@launch
                if (head.state == com.nousresearch.hermesmobile.data.Outbox.SENDING) continue
                if (head.state != com.nousresearch.hermesmobile.data.Outbox.BUSY) return@launch
                if (!appForeground || chat.running || uiState.connectionState != GatewayConnectionState.CONNECTED) continue
                drainQueuedPrompt(chat.runtimeSessionId)
                return@launch
            }
        }
    }

    /** The turn may emit its end before the gateway clears `running`: drain a moment later. */
    private fun drainQueuedPromptSoon(expectedRuntimeId: String) {
        val key = uiState.activeChat?.takeIf { it.runtimeSessionId == expectedRuntimeId }?.let(::composerKey) ?: return
        if (!outbox.hasWaiting(key)) return
        viewModelScope.launch {
            delay(120)
            drainQueuedPrompt(expectedRuntimeId)
        }
    }

    /** A drain can still meet the turn unwinding: "session busy" is transient, as in Desktop's withSessionBusyRetry. */
    private suspend fun <T> retryWhileSessionBusy(enabled: Boolean, call: suspend () -> T): T {
        val deadline = System.currentTimeMillis() + SESSION_BUSY_RETRY_MS
        while (true) {
            try {
                return call()
            } catch (t: GatewayRpcException) {
                val busy = t.message.orEmpty().contains("session busy", ignoreCase = true)
                if (!enabled || !busy || System.currentTimeMillis() >= deadline) throw t
            }
            delay(SESSION_BUSY_RETRY_INTERVAL_MS)
        }
    }

    private fun withBotMentionContext(text: String, activeProfile: String): String {
        if (!text.contains('@')) return text
        val bots = uiState.profiles.filter { it.isBot && it.name != activeProfile }
        if (bots.isEmpty()) return text
        val aliases = buildMap<String, HermesProfile> {
            bots.forEach { bot ->
                put(botMentionHandle(bot).lowercase(), bot)
                put(bot.name.lowercase(), bot)
                val friendly = mentionSlug(bot.label)
                if (friendly.isNotBlank()) putIfAbsent(friendly, bot)
            }
        }
        val found = linkedMapOf<String, HermesProfile>()
        val mention = Regex("(?:^|\\s)@([A-Za-z0-9][A-Za-z0-9._:-]*)", RegexOption.IGNORE_CASE)
        mention.findAll(text).forEach { match ->
            val token = match.groupValues[1].lowercase()
            aliases[token]?.let { found.putIfAbsent(it.name, it) }
        }
        if (found.isEmpty()) return text
        val lines = found.values.map { bot ->
            val handle = botMentionHandle(bot)
            val target = if (bot.name == "default") "hermes" else bot.name
            val title = bot.label.takeIf { it != bot.name }.orEmpty()
            val titlePart = if (title.isNotBlank()) " (\"$title\")" else ""
            val targetPart = if (handle != target) " (message_agent target: \"$target\")" else ""
            "@$handle = agent profile \"${bot.name}\"$titlePart$targetPart"
        }
        return text + "\n\n[@mentions resolved from the Bot Mode roster — the user is referring to: " +
            lines.joinToString("; ") +
            ". If they want one of these agents contacted, compose your own message and send it with your message_agent tool; never forward the user's text verbatim. If this session has no message_agent tool, agent messaging is unavailable here — say so.]"
    }

    private fun botMentionHandle(profile: HermesProfile): String =
        if (profile.name == "default") "hermes" else profile.name

    private fun mentionSlug(value: String): String = value.lowercase()
        .replace(Regex("[^a-z0-9._:-]+"), "-")
        .trim('-')

    private fun runSlashCommand(chat: ActiveChat, command: String) {
        val repo = repository ?: return
        slashCompletionJob?.cancel()
        uiState = uiState.copy(chatDraft = "", slashCompletions = emptyList(), slashQuery = null, slashLoading = false)
        persistComposerSoon(immediate = true)
        when (SlashCommands.local(command)) {
            LocalSlash.NEW -> { newChat(chat.profile); return }
            LocalSlash.RETRY -> { retryLastTurn(); return }
            LocalSlash.COMPRESS -> { compressActiveChat(); return }
            LocalSlash.BRANCH -> { branchActiveChat(); return }
            // The model picker is UI state; ChatThread opens it before reaching here.
            LocalSlash.MODEL, null -> Unit
        }
        viewModelScope.launch {
            runCatching { repo.execSlash(chat.runtimeSessionId, chat.profile, command) }
                .onSuccess { result -> applySlashResult(chat, command, result) }
                .onFailure { t ->
                    // Old gateways without slash.exec: fall back to a plain prompt as before.
                    if (t is GatewayRpcException && t.code == -32601) {
                        uiState.activeChat?.takeIf { it.runtimeSessionId == chat.runtimeSessionId }?.let { open ->
                            enqueueSend(open, command, emptyList())?.let { startIfHead(open, it) }
                        }
                    } else if (uiState.activeChat?.runtimeSessionId == chat.runtimeSessionId) {
                        uiState = uiState.copy(chatDraft = uiState.chatDraft.ifBlank { command }, error = t.message)
                    }
                }
        }
    }

    private suspend fun applySlashResult(chat: ActiveChat, command: String, result: SlashResult) {
        val repo = repository ?: return
        var current = uiState.activeChat?.takeIf { it.runtimeSessionId == chat.runtimeSessionId } ?: return
        if (SlashCommands.rewinds(command)) {
            current = runCatching { repo.reloadTranscript(current) }.getOrDefault(current)
            uiState = uiState.copy(activeChat = current)
        }
        val notice = result.notice.takeIf { it.isNotBlank() }
        when (result.type) {
            "send" -> {
                if (notice != null) uiState = uiState.copy(snackbar = notice)
                if (result.message.isNotBlank()) {
                    // Through the outbox like every send: out now when nothing is ahead, else queued in order.
                    enqueueSend(current, result.message, emptyList())?.let { startIfHead(current, it) }
                }
            }
            "prefill" -> {
                uiState = uiState.copy(chatDraft = result.message, snackbar = notice)
                persistComposerSoon(immediate = true)
            }
            else -> uiState = uiState.copy(
                commandOutput = CommandOutput(command.trim(), result.output.ifBlank { notice ?: string(R.string.a22_no_output) })
            )
        }
    }

    /** Desktop's "Retry": the gateway rewinds the last turn and hands back its prompt to resend. */
    fun retryLastTurn() {
        if (readOnlyActiveChat()) return
        val repo = repository ?: return
        val chat = uiState.activeChat ?: return
        if (chat.running) {
            uiState = uiState.copy(snackbar = string(R.string.a22_retry_busy))
            return
        }
        viewModelScope.launch {
            runCatching { repo.dispatchCommand(chat.runtimeSessionId, chat.profile, "retry") }
                .onSuccess { result -> applySlashResult(chat, "/retry", result) }
                .onFailure { t -> if (uiState.activeChat?.runtimeSessionId == chat.runtimeSessionId) uiState = uiState.copy(error = t.message) }
        }
    }

    /** Branches the open conversation into a new chat (whole history, like Desktop's /branch). */
    fun branchActiveChat() {
        if (readOnlyActiveChat()) return
        val chat = uiState.activeChat ?: return
        val session = uiState.sessions.firstOrNull { it.id == chat.storedSessionId && it.profile == chat.profile }
            ?: HermesSession(id = chat.storedSessionId, profile = chat.profile, title = chat.title, source = chat.source)
        branchSession(session)
    }

    // ------------------------------------------------------------------ live voice call (GPT-Live, or chained + barge-in)

    private var voiceEngine: com.nousresearch.hermesmobile.data.CallEngine? = null
    private var voiceBinding: com.nousresearch.hermesmobile.data.VoiceCallBinding? = null
    private var screenForeground = false
    /** The GPT-Live status check before a call is placed (a second tap meanwhile does nothing). */
    private var callStarting: Job? = null

    /** True while a call runs: the gateway socket must stay up with the screen off. */
    val voiceCallActive: Boolean get() = voiceEngine != null

    /**
     * The call button on a bot chat's header: a live voice conversation with that bot in its own Bot Chat. The call
     * is bound to this chat: any navigation away, push tap, other chat or connection end hangs it up (in the one
     * chat-change reconcile). The words go into the chat as normal turns, so the conversation stays there after.
     *
     * Which engine: GPT-Live (full duplex, talk over it any time) when the bot's profile selects it and has its key
     * (`/api/audio/voice-live/status`, [com.nousresearch.hermesmobile.data.VoiceLive.useLive]), so the server's
     * `voice.voice_chat_mode` is the switch; otherwise, or when the live session can't start, the chained call.
     */
    fun startCall() {
        if (voiceEngine != null || callStarting?.isActive == true || readOnlyActiveChat()) return
        val repo = repository ?: return
        val chat = uiState.activeChat ?: return
        com.nousresearch.hermesmobile.ui.screens.botChatProfile(chat, uiState.profiles) ?: return
        uiState.activeConnectionId ?: return
        val epoch = connectionEpoch
        callStarting = viewModelScope.launch {
            val status = try {
                withTimeoutOrNull(LIVE_STATUS_TIMEOUT_MS) {
                    com.nousresearch.hermesmobile.data.VoiceLiveStatus.parse(
                        repo.rest.scopedApi(chat.profile, "/api/audio/voice-live/status", "GET", null, 5))
                }
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException) null else throw e
            } catch (e: Exception) {
                null // an older server without the route, or no answer: the chained call
            }
            // Still the same chat on the same connection, and nothing started meanwhile.
            val now = uiState.activeChat
            if (connectionEpoch != epoch || voiceEngine != null || repository !== repo ||
                now?.storedSessionId != chat.storedSessionId) return@launch
            placeCall(live = com.nousresearch.hermesmobile.data.VoiceLive.useLive(status))
        }
    }

    /** The chat's recent text turns, the seed for a GPT-Live session (what the voice knows of the conversation). */
    private fun liveHistory(chat: ActiveChat): org.json.JSONArray = com.nousresearch.hermesmobile.data.VoiceLive.toLiveHistory(
        chat.messages
            .filter { (it.role == "user" || it.role == "assistant") && it.content.isNotBlank() && it.displayKind != "internal_notification" }
            .takeLast(40)
            .map { (it.role == "assistant") to com.nousresearch.hermesmobile.data.VoiceSpeech.clean(it.content) }
    )

    /** Starts the call on the open bot chat with GPT-Live ([live]) or the chained engine. */
    private fun placeCall(live: Boolean, fallback: Boolean = false) {
        if (voiceEngine != null || readOnlyActiveChat()) return
        val repo = repository ?: return
        val chat = uiState.activeChat ?: return
        val bot = com.nousresearch.hermesmobile.ui.screens.botChatProfile(chat, uiState.profiles) ?: return
        val connection = uiState.activeConnectionId ?: return
        val app = getApplication<Application>()
        val binding = com.nousresearch.hermesmobile.data.VoiceCallBinding(connectionEpoch, connection, chat.profile,
            chat.storedSessionId, chat.runtimeSessionId)
        val engine: com.nousresearch.hermesmobile.data.CallEngine
        val start: (Boolean) -> Boolean
        if (live) {
            val liveEngine = com.nousresearch.hermesmobile.features.VoiceLiveEngine(app, viewModelScope, repo.rest, chat.profile,
                bot.label, liveHistory(chat), object : com.nousresearch.hermesmobile.features.VoiceLiveEngine.Host {
                    override fun submitLiveTurn(prompt: String, voiceContext: String) = submitVoiceTurn(binding, prompt, false, voiceContext)
                    override fun interruptVoiceTurn() { if (voiceBinding == binding) stopTurn() }
                    override fun voiceCallChanged(ui: com.nousresearch.hermesmobile.data.VoiceCallUi) {
                        if (voiceBinding == binding) uiState = uiState.copy(voiceCall = ui)
                    }
                    override fun voiceCallEnded(reason: com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason) = voiceCallEnded(binding, reason)
                    override fun liveSessionFinished(outcome: com.nousresearch.hermesmobile.data.LiveCloseOutcome) = this@HermesViewModel.liveSessionFinished(outcome)
                })
            engine = liveEngine
            start = liveEngine::start
        } else {
            val chained = com.nousresearch.hermesmobile.features.VoiceCallEngine(app, viewModelScope, repo.rest, chat.profile, bot.label,
                object : com.nousresearch.hermesmobile.features.VoiceCallEngine.Host {
                    override fun submitVoiceTurn(text: String, interrupted: Boolean) = submitVoiceTurn(binding, text, interrupted)
                    override fun interruptVoiceTurn() { if (voiceBinding == binding) stopTurn() }
                    override fun voiceCallChanged(ui: com.nousresearch.hermesmobile.data.VoiceCallUi) {
                        if (voiceBinding == binding) uiState = uiState.copy(voiceCall = ui)
                    }
                    override fun voiceCallEnded(reason: com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason) = voiceCallEnded(binding, reason)
                })
            engine = chained
            start = chained::start
        }
        // The microphone service first (the app is in front now, as Android requires), then the audio. A fallback
        // from GPT-Live finds it already running.
        com.nousresearch.hermesmobile.features.VoiceCallService.start(app, bot.label, connection, chat.profile)
        voiceEngine = engine
        voiceBinding = binding
        if (!start(chat.running)) {
            voiceEngine = null
            voiceBinding = null
            com.nousresearch.hermesmobile.features.VoiceCallService.stop(app)
            uiState = uiState.copy(voiceCall = null, snackbar = string(R.string.call_audio_busy))
            return
        }
        com.nousresearch.hermesmobile.push.AppPresence.callSessions = setOf(chat.storedSessionId, chat.runtimeSessionId)
        onEnvironmentChanged(screenForeground, networkOnline)
        if (fallback) uiState = uiState.copy(snackbar = string(R.string.call_live_fallback))
        // An approval already waiting in this chat is pointed out at once.
        if (uiState.approvalCards.any { it.state == com.nousresearch.hermesmobile.data.ApprovalCards.State.PENDING }) {
            engine.turns.onApprovalWaiting(bot.label)
        }
    }

    fun hangUpCall() { voiceEngine?.hangUp() }
    fun setCallMuted(muted: Boolean) { voiceEngine?.setMuted(muted) }
    fun selectCallRoute(kind: com.nousresearch.hermesmobile.data.CallRouteKind) { voiceEngine?.selectRoute(kind) }

    /**
     * A spoken turn: straight to the gateway as the user's message in the bound chat (never the local queue). From
     * GPT-Live ([voiceContext] set) it is a delegation: the user's last words plus the spoken exchange (surface
     * voice-live); from the chained call, the transcript as a voice turn.
     */
    private fun submitVoiceTurn(binding: com.nousresearch.hermesmobile.data.VoiceCallBinding, text: String, interrupted: Boolean,
                                voiceContext: String? = null) {
        if (voiceBinding != binding) return
        val chat = uiState.activeChat?.takeIf {
            it.storedSessionId == binding.storedSessionId || it.runtimeSessionId == binding.runtimeSessionId
        } ?: run { voiceEngine?.chatClosed(); return }
        // Through the outbox like every send; it goes straight out (even mid-turn) unless something is held ahead of it.
        val entry = if (voiceContext == null) enqueueSend(chat, text, emptyList(), direct = true, voiceTurn = true, interrupted = interrupted)
            else enqueueSend(chat, text, emptyList(), direct = true, voiceContext = voiceContext)
        if (entry == null || !startIfHead(chat, entry)) {
            voiceEngine?.turns?.onVoiceSubmitFailed()
            if (entry != null) uiState = uiState.copy(snackbar = queuedNotice(entry.chatKey))
        }
    }

    /** What a send that did not go out at once says: queued, or waiting behind a message that needs you. */
    private fun queuedNotice(chatKey: String): String =
        string(if (outbox.entries(chatKey).any { it.state in com.nousresearch.hermesmobile.data.Outbox.FENCES })
            R.string.queue_behind_held else R.string.i18n_vm_queued)

    private fun voiceCallEnded(binding: com.nousresearch.hermesmobile.data.VoiceCallBinding, reason: com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason) {
        if (voiceBinding != binding) return
        voiceEngine = null
        voiceBinding = null
        com.nousresearch.hermesmobile.push.AppPresence.callSessions = emptySet()
        if (reason == com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason.LIVE_UNAVAILABLE) {
            // GPT-Live could not start (no key, vendor refused, no connection): the same call goes on, chained.
            placeCall(live = false, fallback = true)
            if (voiceEngine != null) return
        }
        com.nousresearch.hermesmobile.features.VoiceCallService.stop(getApplication())
        val notice = when (reason) {
            com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason.AUDIO_LOST -> string(R.string.call_audio_lost)
            com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason.FAILED -> string(R.string.call_failed)
            com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason.LIVE_DROPPED -> string(R.string.call_live_dropped)
            else -> null
        }
        uiState = uiState.copy(voiceCall = null, snackbar = notice ?: uiState.snackbar)
        onEnvironmentChanged(screenForeground, networkOnline)
    }

    /**
     * A GPT-Live session's end, once known (seconds after the call itself may have ended, or fallen back to chained).
     * Only a confirmed `session.closed` (or no session at all) is quiet; an unconfirmed close is said plainly, so
     * nobody takes a session that may still be open (and billed) at the vendor as ended.
     */
    private fun liveSessionFinished(outcome: com.nousresearch.hermesmobile.data.LiveCloseOutcome) {
        if (outcome is com.nousresearch.hermesmobile.data.LiveCloseOutcome.Unconfirmed) {
            uiState = uiState.copy(snackbar = string(R.string.call_live_close_unconfirmed))
        }
    }

    /** The turn events of the bound chat, fed to the call (payload already matched to the active chat). */
    private fun callTurn(event: String, text: String = "") {
        val turns = voiceEngine?.turns ?: return
        when (event) {
            "start" -> turns.onTurnStarted()
            "delta" -> turns.onTurnDelta(text)
            "end" -> turns.onTurnEnded()
        }
    }

    fun stopTurn() {
        if (readOnlyActiveChat()) return
        val repo = repository ?: return
        val chat = uiState.activeChat ?: return
        viewModelScope.launch {
            runCatching { repo.interrupt(chat.runtimeSessionId, chat.profile) }
                // A stopped turn sends no notice: its claim would let the next turn started elsewhere ring.
                .onSuccess { com.nousresearch.hermesmobile.push.PushDelivery.releaseTurn(getApplication(), chat.storedSessionId) }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun steer(text: String) {
        if (readOnlyActiveChat()) return
        val repo = repository ?: return
        val chat = uiState.activeChat ?: return
        val value = text.trim()
        if (value.isBlank()) return
        viewModelScope.launch {
            runCatching { repo.steer(chat.runtimeSessionId, chat.profile, value) }
                .onSuccess { uiState = uiState.copy(snackbar = string(R.string.i18n_vm_steer_sent)) }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun renameSession(session: HermesSession, title: String) {
        val repo = repository ?: return
        val clean = title.trim()
        if (clean.isBlank()) return
        val old = session
        updateSessionLocal(session.copy(title = clean))
        viewModelScope.launch {
            runCatching { repo.rest.patchSession(session.id, session.profile, JSONObject().put("title", clean)) }
                .onFailure {
                    updateSessionLocal(old)
                    uiState = uiState.copy(error = it.message)
                }
        }
    }

    fun togglePin(session: HermesSession) =
        patchSessionFlag(session, "pinned", !session.pinned) { it.copy(pinned = !session.pinned) }

    fun toggleArchive(session: HermesSession) =
        patchSessionFlag(session, "archived", !session.archived) { it.copy(archived = !session.archived) }

    fun toggleUnread(session: HermesSession) =
        patchSessionFlag(session, "unread", !session.unread) { it.copy(unread = !session.unread) }

    private fun patchSessionFlag(
        session: HermesSession,
        field: String,
        value: Boolean,
        optimistic: (HermesSession) -> HermesSession
    ) {
        val repo = repository ?: return
        val old = session
        updateSessionLocal(optimistic(session))
        viewModelScope.launch {
            val targetId = if (field == "pinned") session.lineageRootId ?: session.id else session.id
            runCatching { repo.rest.patchSession(targetId, session.profile, JSONObject().put(field, value)) }
                .onFailure {
                    updateSessionLocal(old)
                    uiState = uiState.copy(error = it.message)
                }
        }
    }

    fun deleteSession(session: HermesSession) {
        val repo = repository ?: return
        val oldSessions = uiState.sessions
        val oldSearch = uiState.sessionSearchResults
        uiState = uiState.copy(
            sessions = oldSessions.filterNot { sameSession(it, session) },
            sessionSearchResults = oldSearch.filterNot { sameSession(it, session) }
        )
        viewModelScope.launch {
            runCatching { repo.rest.deleteSession(session.id, session.profile) }
                .onFailure {
                    uiState = uiState.copy(sessions = oldSessions, sessionSearchResults = oldSearch, error = it.message)
                }
        }
    }

    private fun updateSessionLocal(updated: HermesSession) {
        uiState = uiState.copy(
            sessions = uiState.sessions.map { if (sameSession(it, updated)) updated else it },
            sessionSearchResults = uiState.sessionSearchResults.map { if (sameSession(it, updated)) updated else it }
        )
    }

    private fun sameSession(a: HermesSession, b: HermesSession): Boolean =
        a.id == b.id && a.profile == b.profile

    fun createCron(profile: String, draft: CronDraft) {
        val repo = repository ?: return
        viewModelScope.launch {
            runCatching { repo.rest.createCron(profile, draft) }
                .onSuccess {
                    uiState = uiState.copy(snackbar = string(R.string.i18n_vm_routine_created))
                    refreshCron()
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun updateCron(job: CronJob, draft: CronDraft) {
        val repo = repository ?: return
        viewModelScope.launch {
            runCatching { repo.rest.updateCron(job.profile, job.id, draft) }
                .onSuccess { updated ->
                    if (repository !== repo) return@onSuccess
                    uiState = uiState.copy(
                        cronJobs = uiState.cronJobs.map { if (it.id == updated.id && it.profile == updated.profile) updated else it },
                        snackbar = string(R.string.i18n_vm_routine_updated)
                    )
                    loadCronRuns(updated)
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun pauseCron(job: CronJob) = mutateCron { repo -> repo.rest.pauseCron(job.profile, job.id) }
    fun resumeCron(job: CronJob) = mutateCron { repo -> repo.rest.resumeCron(job.profile, job.id) }
    fun triggerCron(job: CronJob) = mutateCron(message = string(R.string.i18n_vm_routine_queued)) { repo -> repo.rest.triggerCron(job.profile, job.id) }

    fun deleteCron(job: CronJob) {
        val repo = repository ?: return
        viewModelScope.launch {
            runCatching { repo.rest.deleteCron(job.profile, job.id) }
                .onSuccess {
                    uiState = uiState.copy(cronRuns = uiState.cronRuns - cronRunKey(job))
                    refreshCron()
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun loadCronRuns(job: CronJob) {
        val repo = repository ?: return
        val key = cronRunKey(job)
        viewModelScope.launch {
            runCatching { repo.rest.cronRuns(job.profile, job.id, limit = 20) }
                .onSuccess { runs -> uiState = uiState.copy(cronRuns = uiState.cronRuns + (key to runs)) }
                .onFailure { t ->
                    // Older gateways may not expose run history yet. Keep the rest of Cron usable.
                    if (t !is HermesHttpException || t.status != 404) uiState = uiState.copy(error = t.message)
                }
        }
    }

    fun instantiateCronBlueprint(profile: String, blueprint: AutomationBlueprint, values: Map<String, String>) {
        val repo = repository ?: return
        viewModelScope.launch {
            runCatching { repo.rest.instantiateCronBlueprint(profile, blueprint.id, values) }
                .onSuccess {
                    uiState = uiState.copy(snackbar = string(R.string.i18n_vm_blueprint, blueprint.name))
                    refreshCron()
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    private fun cronRunKey(job: CronJob): String = "${job.profile}:${job.id}"

    private fun mutateCron(message: String? = null, action: suspend (HermesRepository) -> CronJob) {
        val repo = repository ?: return
        viewModelScope.launch {
            runCatching { action(repo) }
                .onSuccess { updated ->
                    if (repository !== repo) return@onSuccess
                    uiState = uiState.copy(
                        cronJobs = uiState.cronJobs.map {
                            if (it.id == updated.id && it.profile == updated.profile) updated else it
                        },
                        snackbar = message
                    )
                }
                .onFailure { if (repository === repo) uiState = uiState.copy(error = it.message) }
        }
    }

    private fun refreshCron() {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            coroutineScope {
                val jobs = async { runCatching { repo.rest.cronJobs("all") } }
                val targets = async { runCatching { repo.rest.cronDeliveryTargets(profile) } }
                val blueprints = async { runCatching { repo.rest.cronBlueprints(profile) } }
                jobs.await()
                    .onSuccess { list -> if (repository === repo) uiState = uiState.copy(cronJobs = list) }
                    .onFailure { if (repository === repo) uiState = uiState.copy(error = it.message) }
                targets.await().onSuccess { list ->
                    if (repository === repo && uiState.selectedProfile == profile) uiState = uiState.copy(cronDeliveryTargets = list)
                }
                blueprints.await().onSuccess { list ->
                    if (repository === repo && uiState.selectedProfile == profile) uiState = uiState.copy(cronBlueprints = list)
                }
            }
        }
    }

    // ---- Routines tab (Tzvi 2026-11-18, Nova option A) -------------------------------------------------------------

    private val routineStore by lazy { com.nousresearch.hermesmobile.data.RoutineStore(getApplication()) }
    private var routineLocalCache: com.nousresearch.hermesmobile.data.RoutineFeed.Local? = null
    /** What each bot's chat holds, by routeKey, for [routineScanRepo] only (another server starts over). */
    private val routineScans = mutableMapOf<String, com.nousresearch.hermesmobile.data.RoutineFeed.BotScan>()
    private var routineScanRepo: HermesRepository? = null
    private var routineJob: Job? = null
    private var routineRefreshedAt = 0L

    private fun routineLocal(): com.nousresearch.hermesmobile.data.RoutineFeed.Local =
        routineLocalCache ?: routineStore.load().also { routineLocalCache = it }

    private fun saveRoutineLocal(next: com.nousresearch.hermesmobile.data.RoutineFeed.Local) {
        routineLocalCache = next
        routineStore.save(next)
        rebuildRoutines()
    }

    /**
     * Reads every bot's chat on this server from the newest row back to the start of yesterday (after the first read,
     * only down to the last row read before), plus the job list, and rebuilds the feed. At most every
     * [ROUTINE_REFRESH_MS] unless [force]; one read at a time.
     */
    fun refreshRoutines(force: Boolean = false) {
        val repo = repository ?: return
        if (routineJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (!force && now - routineRefreshedAt < ROUTINE_REFRESH_MS) { rebuildRoutines(); return }
        val bots = uiState.botRoster.filter { it.activeConnection && it.profile.isBot }
        // The roster isn't in yet: no read, and no stamp (the next roster refresh reads).
        if (bots.isEmpty()) return
        routineRefreshedAt = now
        if (routineScanRepo !== repo) { routineScans.clear(); routineScanRepo = repo }
        val start = com.nousresearch.hermesmobile.data.RoutineFeed.window(now).yesterdaySec
        routineJob = viewModelScope.launch {
            uiState = uiState.copy(routinesLoading = true)
            runCatching { repo.rest.cronJobs("all") }.onSuccess { if (repository === repo) uiState = uiState.copy(cronJobs = it) }
            val gate = kotlinx.coroutines.sync.Semaphore(3)
            coroutineScope {
                bots.map { bot ->
                    async {
                        val sid = bot.profile.canonicalResolvedSession ?: bot.profile.canonicalSession ?: return@async
                        gate.acquire()
                        try {
                            runCatching { scanRoutineChat(repo, bot, sid, start) }
                                .onFailure { android.util.Log.w("HermesRoutines", "reading ${bot.profile.name} failed: ${it.message}") }
                        } finally { gate.release() }
                    }
                }.awaitAll()
            }
            if (repository === repo) uiState = uiState.copy(routinesLoading = false)
            rebuildRoutines()
        }
    }

    private suspend fun scanRoutineChat(repo: HermesRepository, bot: RoutedBot, sessionId: String, startSec: Long) {
        val old = routineScans[bot.routeKey]
        val fetched = mutableListOf<ChatMessage>()
        var offset = 0
        for (page in 0 until ROUTINE_MAX_PAGES) {
            val got = repo.rest.sessionMessagesPage(sessionId, bot.profile.name, limit = ROUTINE_PAGE, offset = offset, order = "latest")
            fetched += got.messages
            if (got.returned < ROUTINE_PAGE ||
                com.nousresearch.hermesmobile.data.RoutineFeed.pageReachedKnown(got.messages, old, sessionId, startSec)) break
            offset += got.returned
        }
        if (repository !== repo) return
        routineScans[bot.routeKey] = com.nousresearch.hermesmobile.data.RoutineFeed.merge(old, sessionId, fetched, startSec)
    }

    private fun rebuildRoutines() {
        val bots = uiState.botRoster.filter { it.activeConnection }
        val scans = bots.mapNotNull { b -> routineScans[b.routeKey]?.let { b.routeKey to (b.profile.name to it) } }.toMap()
        val jobs = uiState.cronJobs.map {
            com.nousresearch.hermesmobile.data.RoutineFeed.JobInfo(
                it.profile, it.name, it.lastStatus, (it.lastRunAt ?: 0L) / 1000L,
                it.deliveryTargets.any { t -> t.startsWith(com.nousresearch.hermesmobile.data.RoutineFeed.PHONE_TARGET) }
            )
        }
        uiState = uiState.copy(
            routineFeed = com.nousresearch.hermesmobile.data.RoutineFeed.build(scans, jobs, routineLocal(), System.currentTimeMillis()),
            botLastLines = scans.mapValues { it.value.second.lastText }.filterValues { it.isNotBlank() }
        )
    }

    /** The Routines tab is on screen with these cards needing attention: their dot goes. */
    fun markRoutinesSeen(keys: Collection<String>) {
        val local = routineLocal()
        if (keys.isEmpty() || local.seen.containsAll(keys)) return
        saveRoutineLocal(local.copy(seen = local.seen + keys))
    }

    /** "Got it" on a card that fixed itself. */
    fun dismissRoutine(card: com.nousresearch.hermesmobile.data.RoutineFeed.Card) {
        val local = routineLocal()
        saveRoutineLocal(local.copy(dismissed = local.dismissed + card.key))
    }

    /**
     * Dismiss (swipe or the sheet's button) or its Undo / Restore: the card leaves or rejoins the feed and the dot. On
     * this phone only: nothing is sent to the bot or anywhere else. Per card key, so the routine's next run still shows.
     */
    fun hideRoutine(card: com.nousresearch.hermesmobile.data.RoutineFeed.Card, hide: Boolean) {
        val local = routineLocal()
        if ((card.key in local.hidden) == hide) return
        saveRoutineLocal(local.copy(hidden = if (hide) local.hidden - card.key + card.key else local.hidden - card.key))
    }

    private fun routineBot(card: com.nousresearch.hermesmobile.data.RoutineFeed.Card): RoutedBot? =
        uiState.botRoster.firstOrNull { it.routeKey == card.routeKey && it.activeConnection }

    /** "Reply to …" / "Open in chat": that bot's chat, nothing sent. */
    fun openRoutineBot(card: com.nousresearch.hermesmobile.data.RoutineFeed.Card) {
        routineBot(card)?.let { openBot(it.profile) }
    }

    /**
     * "Send N answers" on a budget card: one normal message to that bot's chat ("1 Groceries, 2 Clothing"), only the
     * rows tapped. They are marked answered on this card once the outbox has the message; the rest stay open.
     */
    fun answerRoutine(tapped: com.nousresearch.hermesmobile.data.RoutineFeed.Card, picks: Map<Int, String>) {
        // The card as it is now: a newer list that came in while the sheet was open makes this one unanswerable.
        val card = uiState.routineFeed.all.firstOrNull { it.key == tapped.key } ?: return
        val asked = card.unanswered.map { it.n }.toSet()
        val chosen = picks.filter { (n, v) -> n in asked && v.isNotBlank() }
        val text = com.nousresearch.hermesmobile.data.RoutineFeed.answerText(chosen)
        if (!card.answerable || text.isBlank()) return
        val bot = routineBot(card) ?: return
        openBot(bot.profile, talk = BotSend.Text(text) {
            val local = routineLocal()
            saveRoutineLocal(local.copy(
                answered = local.answered + (card.key to (local.answered[card.key].orEmpty() + chosen)),
                sent = (local.sent + text)
            ))
        })
    }

    /** "Ask Ezra to fix": a plain message to the chief's chat naming the routine, its bot, the time and the error line. */
    fun askToFixRoutine(card: com.nousresearch.hermesmobile.data.RoutineFeed.Card) {
        val chief = com.nousresearch.hermesmobile.data.BotHome.chief(uiState.botRoster.filter { it.profile.isBot }) ?: return
        val botLabel = routineBot(card)?.label ?: card.profile
        val time = com.nousresearch.hermesmobile.data.BotHome.timeLabel(card.atSec, use24h = android.text.format.DateFormat.is24HourFormat(getApplication()))
        val text = com.nousresearch.hermesmobile.data.RoutineFeed.fixRequest(card, botLabel, time)
        openBot(chief.profile, talk = BotSend.Text(text) {
            val local = routineLocal()
            saveRoutineLocal(local.copy(sent = local.sent + text))
        })
    }

    private suspend fun refreshCronSupport(profile: String) {
        val repo = repository ?: return
        coroutineScope {
            val targets = async { runCatching { repo.rest.cronDeliveryTargets(profile) }.getOrDefault(listOf(CronDeliveryTarget("local", "Local"))) }
            val blueprints = async { runCatching { repo.rest.cronBlueprints(profile) }.getOrDefault(emptyList()) }
            val targetList = targets.await()
            val blueprintList = blueprints.await()
            if (uiState.selectedProfile == profile && repository === repo) {
                uiState = uiState.copy(cronDeliveryTargets = targetList, cronBlueprints = blueprintList)
            }
        }
    }

    fun setMessagingEnabled(platform: MessagingPlatform, enabled: Boolean) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.updateMessagingPlatform(profile, platform.id, enabled = enabled) }
                .onSuccess { result ->
                    val action = if (enabled) "enabled" else "disabled"
                    val hotServed = result.optBooleanOrNull("hot_served")
                    uiState = uiState.copy(
                        snackbar = when (hotServed) {
                            true -> "${platform.name} $action · applied live"
                            false -> "${platform.name} $action · restart gateway to apply"
                            null -> "${platform.name} $action"
                        }
                    )
                    refreshMessagingAndPairing()
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun saveMessagingPlatform(platform: MessagingPlatform, env: Map<String, String>, clearEnv: List<String>) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        val changed = env.filterValues { it.isNotBlank() }
        viewModelScope.launch {
            runCatching { repo.rest.updateMessagingPlatform(profile, platform.id, env = changed, clearEnv = clearEnv) }
                .onSuccess { result ->
                    val hotServed = result.optBooleanOrNull("hot_served")
                    uiState = uiState.copy(
                        snackbar = when (hotServed) {
                            true -> "${platform.name} configuration applied live"
                            false -> "${platform.name} configuration saved · restart gateway to apply"
                            null -> "${platform.name} configuration saved"
                        }
                    )
                    refreshMessagingAndPairing()
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun testMessagingPlatform(platform: MessagingPlatform) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.testMessagingPlatform(profile, platform.id) }
                .onSuccess { result ->
                    val message = result.optString("message").ifBlank {
                        val connected = result.optBoolean("connected", result.optBoolean("gateway_running", false))
                        if (connected) "${platform.name} is connected" else "${platform.name} test completed"
                    }
                    uiState = uiState.copy(snackbar = message)
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun restartMessagingGateway() {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.restartGateway(profile) }
                .onSuccess { uiState = uiState.copy(snackbar = string(R.string.i18n_vm_restart)) }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun startTelegramOnboarding(botName: String = "") {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        telegramOnboardingPollingJob?.cancel()
        viewModelScope.launch {
            runCatching { repo.rest.startTelegramOnboarding(profile, botName) }
                .onSuccess { onboarding ->
                    if (uiState.selectedProfile != profile || repository !== repo) return@onSuccess
                    uiState = uiState.copy(telegramOnboarding = onboarding)
                    pollTelegramOnboarding(profile, onboarding)
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    private fun pollTelegramOnboarding(profile: String, initial: TelegramOnboarding) {
        val repo = repository ?: return
        telegramOnboardingPollingJob?.cancel()
        telegramOnboardingPollingJob = viewModelScope.launch {
            repeat(150) {
                delay(2_000)
                if (!appForeground || !networkOnline || repository !== repo || uiState.selectedProfile != profile) return@launch
                val latest = runCatching { repo.rest.telegramOnboardingStatus(profile, initial.pairingId) }.getOrNull()
                    ?: return@repeat
                uiState = uiState.copy(
                    telegramOnboarding = initial.copy(
                        status = latest.status,
                        botUsername = latest.botUsername,
                        ownerUserId = latest.ownerUserId,
                        expiresAt = latest.expiresAt
                    )
                )
                if (latest.status.lowercase() in setOf("ready", "expired", "cancelled", "failed", "error")) return@launch
            }
        }
    }

    fun applyTelegramOnboarding(allowedUserIds: List<String>) {
        val repo = repository ?: return
        val onboarding = uiState.telegramOnboarding ?: return
        val profile = uiState.selectedProfile
        telegramOnboardingPollingJob?.cancel()
        viewModelScope.launch {
            runCatching { repo.rest.applyTelegramOnboarding(profile, onboarding.pairingId, allowedUserIds.filter(String::isNotBlank)) }
                .onSuccess {
                    uiState = uiState.copy(telegramOnboarding = null, snackbar = string(R.string.i18n_vm_telegram))
                    refreshMessagingAndPairing()
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun cancelTelegramOnboarding() {
        val repo = repository ?: return
        val onboarding = uiState.telegramOnboarding ?: return
        val profile = uiState.selectedProfile
        telegramOnboardingPollingJob?.cancel()
        viewModelScope.launch {
            runCatching { repo.rest.cancelTelegramOnboarding(profile, onboarding.pairingId) }
            if (uiState.selectedProfile == profile) uiState = uiState.copy(telegramOnboarding = null)
        }
    }

    fun approvePairing(user: PairingUser) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.approvePairing(profile, user) }
                .onSuccess { refreshMessagingAndPairing() }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun revokePairing(user: PairingUser) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.revokePairing(profile, user.platform, user.userId) }
                .onSuccess { refreshMessagingAndPairing() }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun clearPendingPairing() {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.clearPendingPairing(profile) }
                .onSuccess {
                    uiState = uiState.copy(snackbar = string(R.string.i18n_vm_pairing_cleared))
                    refreshMessagingAndPairing()
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun createWebhook(draft: WebhookDraft) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.createWebhook(profile, draft) }
                .onSuccess { result ->
                    val route = result.optJSONObject("route") ?: result.optJSONObject("subscription")
                    val secret = result.optString("secret").ifBlank { result.optString("hmac_secret") }
                    val url = result.optString("url").ifBlank { result.optString("route_url").ifBlank { route?.optString("url").orEmpty() } }
                    uiState = uiState.copy(
                        webhookReceipt = if (secret.isNotBlank() || url.isNotBlank()) WebhookReceipt(draft.name, url, secret) else null,
                        snackbar = if (secret.isBlank() && url.isBlank()) string(R.string.i18n_vm_webhook) else null
                    )
                    refreshMessagingAndPairing()
                }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun setWebhookEnabled(route: WebhookRoute, enabled: Boolean) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.setWebhookEnabled(profile, route.name, enabled) }
                .onSuccess { refreshMessagingAndPairing() }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun deleteWebhook(route: WebhookRoute) {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        viewModelScope.launch {
            runCatching { repo.rest.deleteWebhook(profile, route.name) }
                .onSuccess { refreshMessagingAndPairing() }
                .onFailure { uiState = uiState.copy(error = it.message) }
        }
    }

    fun dismissWebhookReceipt() {
        uiState = uiState.copy(webhookReceipt = null)
    }

    private suspend fun refreshMessagingAndPairing() {
        val repo = repository ?: return
        val profile = uiState.selectedProfile
        coroutineScope {
            val messaging = async { runCatching { repo.rest.messagingPlatforms(profile) } }
            val pairing = async { runCatching { repo.rest.pairing(profile) }.getOrDefault(emptyList<PairingUser>() to emptyList()) }
            val webhooks = async { runCatching { repo.rest.webhooks(profile) }.getOrDefault(WebhookState()) }
            val messagingResult = messaging.await()
            val pairingResult = pairing.await()
            val webhookResult = webhooks.await()
            if (uiState.selectedProfile == profile && repository === repo) {
                messagingResult.onSuccess { list ->
                    uiState = uiState.copy(
                        messaging = list,
                        pendingPairing = pairingResult.first,
                        approvedPairing = pairingResult.second,
                        webhooks = webhookResult
                    )
                }.onFailure { uiState = uiState.copy(error = it.message) }
            }
        }
    }

    fun answerApproval(choice: String) {
        val interaction = uiState.interaction ?: return
        // Only what the dialog offered: a proposed file edit (Deny-only) or anything unlisted answers deny.
        val offered = com.nousresearch.hermesmobile.data.ApprovalCards.dialogChoices(interaction.params)
        val answer = if (choice in offered) choice else "deny"
        if (com.nousresearch.hermesmobile.data.GatewayApprovals.isGateway(interaction)) {
            // The dialog offers only what the plugin listed (once/deny); anything else is a deny.
            answerGatewayApproval(interaction, if (answer == "once") "once" else "deny")
        } else repository?.gateway?.respond(interaction.requestId, JSONObject().put("choice", answer))
        completeInteraction(interaction.requestId)
        clearApprovalNotices(interaction.params.optString("session_id"))
    }

    fun answerInteraction(value: String) {
        val interaction = uiState.interaction ?: return
        val result = when (interaction.method) {
            "clarify" -> JSONObject().put("answer", value)
            "sudo", "secret", "vault.code", "vault.unlock_prompt", "vault.save_login" -> JSONObject().put("value", value)
            else -> JSONObject().put("value", value)
        }
        repository?.gateway?.respond(interaction.requestId, result)
        completeInteraction(interaction.requestId)
    }

    fun answerClarifyBatch(answers: Map<String, String>) {
        val interaction = uiState.interaction ?: return
        if (interaction.method != "clarify") return
        val payload = JSONObject(answers)
        interaction.params.optJSONObject("answers")?.let { locked ->
            locked.keys().forEach { key -> payload.put(key, locked.opt(key)) }
        }
        repository?.gateway?.respond(interaction.requestId, JSONObject().put("answers", payload))
        completeInteraction(interaction.requestId)
    }

    fun cancelInteraction() {
        val interaction = uiState.interaction ?: return
        if (com.nousresearch.hermesmobile.data.GatewayApprovals.isGateway(interaction)) {
            answerGatewayApproval(interaction, "deny")
            completeInteraction(interaction.requestId)
            return
        }
        when (interaction.method) {
            "clarify" -> repository?.gateway?.respond(interaction.requestId, JSONObject())
            "approval" -> repository?.gateway?.respond(interaction.requestId, JSONObject().put("choice", "deny"))
            "sudo", "secret", "vault.code", "vault.unlock_prompt", "vault.save_login" ->
                repository?.gateway?.respond(interaction.requestId, JSONObject().put("value", ""))
            else -> repository?.gateway?.reject(interaction.requestId, "Cancelled by user", -32800)
        }
        completeInteraction(interaction.requestId)
    }

    // ---- Inline approval cards (bot chats) -------------------------------------------------------------------
    private val approvalStore by lazy { com.nousresearch.hermesmobile.data.ApprovalCardStore(getApplication()) }

    private fun showInlineApproval(request: ServerInteraction) {
        completeInteraction(request.requestId) // never both a card and a dialog for one request
        val card = com.nousresearch.hermesmobile.data.ApprovalCards.fromRequest(request.requestId, request.params, System.currentTimeMillis())
        val known = uiState.approvalCards.any { it.requestId == card.requestId }
        uiState = uiState.copy(approvalCards = com.nousresearch.hermesmobile.data.ApprovalCards.upsert(uiState.approvalCards, card))
        // On a call the card is on the call screen too; the voice points at it (approve by tap only, never by voice).
        if (!known && card.state == com.nousresearch.hermesmobile.data.ApprovalCards.State.PENDING) {
            voiceEngine?.let { engine -> uiState.voiceCall?.label?.let { engine.turns.onApprovalWaiting(it) } }
        }
        // The card is there to tap: a notice for this chat's approval would only double it (t_72896471).
        clearNoticesOfShownCards()
    }

    /**
     * THE single reconcile of per-chat state (Tzvi, 2026-11-15: one place, not path by path). It runs on every change of
     * what is on screen — the [uiState] setter calls it whenever the open chat, page, room, channels list or connection
     * changes, whichever path changed it — and on every navigation intent through [navigate], before the screen changes.
     * Each run, via [com.nousresearch.hermesmobile.data.ChatChange]:
     *  - (a) discards a pending "Talk to …" recording that is no longer for what is happening (P1);
     *  - (b) sends waiting approval cards of a bot chat no longer on screen to the dialog, and the dialog's (and held)
     *    approvals for the bot chat on screen back into it as cards, with its answered cards (P2);
     *  - drops approvals of an ended connection.
     */
    private fun reconcileChatChange() {
        if (!chatChangeArmed || reconcilingChatChange) return
        reconcilingChatChange = true
        try {
            // The channels list belongs to the bots page and Bot details to its bot's chat: close them once those are gone.
            val settled = settleOverlays(uiState)
            if (settled != uiState) uiStateValue = settled
            chatOpeningJob?.cancel()
            val chat = uiState.activeChat
            val view = chatViewOf(uiState, connectionEpoch)
            // The open chat changed: its queue lane is its outbox (Shomer t_478c28f5), whichever path opened it.
            refreshOutboxView()
            // A live call belongs to one bot chat: once that chat is not what is on screen, the call hangs up here.
            voiceBinding?.let { if (!it.stillOn(view)) voiceEngine?.chatClosed() }
            val moves = chatChange.reconcile(view, navigationGeneration, listOfNotNull(uiState.interaction) + uiState.interactionQueue)
            val surface = view.surface
            val pending = approvalRouter.pendingIds
            val stored = chat?.takeIf { surface != null }?.let { approvalStore.load(it.profile, it.storedSessionId) }.orEmpty()
            val keepPending = uiState.approvalCards.filter { it.state == com.nousresearch.hermesmobile.data.ApprovalCards.State.PENDING && it.requestId in pending }
            uiState = uiState.copy(approvalCards = (stored + keepPending).sortedBy { it.createdAtMs })
            moves.toCards.forEach(::showInlineApproval)
            moves.toDialog.forEach(::enqueueInteraction)
            // A chat opened with a card already waiting in it: that chat's approval notices go (t_72896471).
            clearNoticesOfShownCards()
            // What is on screen changed: ask at once for approvals waiting in a turn the gateway owns.
            gatewayApprovalsPoke.trySend(Unit)
        } finally {
            reconcilingChatChange = false
        }
        // Defensive: nothing above changes the view, but if it ever does, the new view is reconciled too.
        if (chatChange.differs(chatViewOf(uiState, connectionEpoch))) reconcileChatChange()
    }

    /**
     * A navigation intent (open a chat or a bot, new chat, branch, create a bot, open a channel or the channels list,
     * close the chat, disconnect): it supersedes any open still in flight, and per-chat state is reconciled at once,
     * before the screen changes. Returns the new navigation generation.
     */
    private fun navigate(): Long {
        val generation = ++navigationGeneration
        // A navigation leaves the chat a live call is bound to: hang up now, not once the new screen lands.
        voiceEngine?.chatClosed()
        // A navigation from outside the palette (a push tap) must not land hidden behind Search or Bot details.
        if (uiState.searchOpen || uiState.botDetails != null) uiState = uiState.copy(searchOpen = false, botDetails = null)
        reconcileChatChange()
        return generation
    }

    private var chatOpeningJob: Job? = null

    /** A chat is about to open (or re-resume): hold its replayed approvals until it is on screen, 15 s at most. */
    private fun beginChatOpen() {
        approvalRouter.beginOpen()
        chatOpeningJob?.cancel()
        chatOpeningJob = viewModelScope.launch { delay(15_000); if (approvalRouter.opening) reconcileChatChange() }
    }

    /** A card only for the bot chat on screen; while a chat opens its replayed requests wait to be sorted. */
    private fun routeApproval(request: ServerInteraction) {
        when (approvalRouter.onRequest(request, chatViewOf(uiState, connectionEpoch).surface)) {
            com.nousresearch.hermesmobile.data.InlineApprovalRouter.Route.CARD -> showInlineApproval(request)
            com.nousresearch.hermesmobile.data.InlineApprovalRouter.Route.HOLD -> Unit
            com.nousresearch.hermesmobile.data.InlineApprovalRouter.Route.DIALOG -> enqueueInteraction(request)
        }
    }

    // ---- One card per approval, and no notice beside it (t_72896471) ---------------------------------------------
    /** Approvals the gateway-served wire settled (answered anywhere, timed out): their plugin twin is never shown. */
    private val wireSettledApprovals = LinkedHashSet<String>()

    /** The wire's own approval ids this phone knows: cards (answered ones too), held, the dialog and its queue, settled. */
    private fun wireApprovalIds(): Set<String> =
        (uiState.approvalCards.map { it.requestId } + approvalRouter.requests.map { it.requestId } +
            listOfNotNull(uiState.interaction).map { it.requestId } + uiState.interactionQueue.map { it.requestId })
            .filterNot { com.nousresearch.hermesmobile.data.GatewayApprovals.isGateway(it) }.toSet() + wireSettledApprovals

    /**
     * An approval from the chat socket. Its plugin twin (`gw:` + the same id) leaves the card or dialog: the wire's card
     * offers Always and is answered on the socket. False when the twin was already answered on this phone: nothing to show.
     */
    private fun adoptWireApproval(request: ServerInteraction): Boolean {
        if (com.nousresearch.hermesmobile.data.GatewayApprovals.isGateway(request.requestId)) return true
        val twin = com.nousresearch.hermesmobile.data.GatewayApprovals.twinOf(request.requestId)
        if (twin in gatewayApprovalsAnswered) return false
        completeInteraction(twin)
        withdrawInlineApproval(twin)
        return true
    }

    /** The wire says [id] is settled: a card or dialog still waiting for it (or its twin) goes, and so does its notice. */
    private fun settleWireApproval(id: String, session: String) {
        wireSettledApprovals += id
        while (wireSettledApprovals.size > 200) wireSettledApprovals.remove(wireSettledApprovals.first())
        val twin = com.nousresearch.hermesmobile.data.GatewayApprovals.twinOf(id)
        listOf(id, twin).forEach { completeInteraction(it); withdrawInlineApproval(it) }
        clearApprovalNotices(session)
    }

    /** Where each card answered on the wire was saved, until Hermes confirms or not (a chat may be left meanwhile). */
    private val wireAnswerStores = LinkedHashMap<String, Pair<String, String>>()

    /**
     * Hermes did not confirm a wire answer (failed, timed out; Shomer t_5a8bbbfa). The card no longer claims it, here and
     * where it was saved, so it stops hiding the plugin twin, and the listing is asked at once: if the approval still
     * waits, it is back as a card to answer (or in the dialog); if the answer went in after all, it is not listed.
     */
    private fun unconfirmedWireAnswer(payload: JSONObject) {
        val id = payload.optString("prompt_id").takeIf { it.isNotBlank() } ?: return
        val store = wireAnswerStores.remove(id)
        if (id in wireSettledApprovals) return // settled meanwhile: nothing waits, nothing to say
        val cards = com.nousresearch.hermesmobile.data.GatewayApprovals.unconfirmedWireAnswer(uiState.approvalCards, id)
        if (cards != uiState.approvalCards) {
            uiState = uiState.copy(approvalCards = cards)
            uiState.activeChat?.let { approvalStore.save(it.profile, it.storedSessionId, cards) }
        }
        store?.takeIf { (profile, sid) -> uiState.activeChat?.let { it.profile == profile && it.storedSessionId == sid } != true }?.let { (profile, sid) ->
            val saved = approvalStore.load(profile, sid)
            val kept = com.nousresearch.hermesmobile.data.GatewayApprovals.unconfirmedWireAnswer(saved, id)
            if (kept != saved) approvalStore.save(profile, sid, kept)
        }
        uiState = uiState.copy(error = payload.optString("message").ifBlank { "Hermes did not take the answer" })
        gatewayApprovalsPoke.trySend(Unit)
    }

    /** The key a notice of the chat on screen carries (as [HermesMobileApp] sets [com.nousresearch.hermesmobile.push.AppPresence]). */
    private fun openNoticeSession(): String? =
        if (uiState.section == MainSection.CHAT) uiState.activeChat?.storedSessionId
        else if (uiState.section == MainSection.BOTS) uiState.activeGroup?.room?.roomId?.let { "room:$it" } else null

    /**
     * Takes [session]'s approval notices out of the shade: its card is on screen with the app in front, or it was answered
     * or settled. The server's `approval_resolved` withdraws them too; this is at once and covers a suppressed resend.
     */
    private fun clearApprovalNotices(session: String?) {
        val sid = session?.takeIf { it.isNotBlank() } ?: return
        val connection = uiState.activeConnectionId.orEmpty()
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) { runCatching { com.nousresearch.hermesmobile.push.PushClear.clearApprovals(app, sid, connection) } }
    }

    /** A waiting card is in the chat on screen and the screen is on: that chat's approval notices are redundant. */
    private fun clearNoticesOfShownCards() {
        if (!screenForeground || chatViewOf(uiState, connectionEpoch).surface == null) return
        if (uiState.approvalCards.none { it.state == com.nousresearch.hermesmobile.data.ApprovalCards.State.PENDING }) return
        clearApprovalNotices(openNoticeSession())
    }

    fun answerInlineApproval(requestId: String, choice: String) {
        if (choice !in setOf("once", "always", "deny")) return
        // "Always" only where Hermes offered it on this request; "once" not on a Deny-only one.
        if (choice == "always" && uiState.approvalCards.none { it.requestId == requestId && it.allowAlways }) return
        if (choice == "once" && uiState.approvalCards.any { it.requestId == requestId && !it.allowOnce }) return
        val request = approvalRouter.answer(requestId) ?: return
        if (com.nousresearch.hermesmobile.data.GatewayApprovals.isGateway(request)) answerGatewayApproval(request, choice)
        else repository?.gateway?.respond(request.requestId, JSONObject().put("choice", choice))
        val cards = com.nousresearch.hermesmobile.data.ApprovalCards.resolve(uiState.approvalCards, requestId, choice, System.currentTimeMillis())
        uiState = uiState.copy(approvalCards = cards)
        uiState.activeChat?.let { approvalStore.save(it.profile, it.storedSessionId, cards) }
        // A wire answer is unconfirmed until Hermes takes it: remember where the card was saved (unconfirmedWireAnswer).
        if (!com.nousresearch.hermesmobile.data.GatewayApprovals.isGateway(request)) uiState.activeChat?.let {
            wireAnswerStores[requestId] = it.profile to it.storedSessionId
            while (wireAnswerStores.size > 50) wireAnswerStores.remove(wireAnswerStores.keys.first())
        }
        // Answered on the card: its notice goes now, not only when approval_resolved arrives.
        clearApprovalNotices(openNoticeSession())
    }

    private fun withdrawInlineApproval(requestId: String) {
        if (!approvalRouter.withdraw(requestId)) return
        uiState = uiState.copy(approvalCards = com.nousresearch.hermesmobile.data.ApprovalCards.withdraw(uiState.approvalCards, requestId))
    }

    private fun enqueueInteraction(request: ServerInteraction) {
        val current = uiState.interaction
        if (current?.requestId == request.requestId ||
            uiState.interactionQueue.any { it.requestId == request.requestId }
        ) return

        if (current == null) {
            uiState = uiState.copy(interaction = request)
        } else {
            uiState = uiState.copy(interactionQueue = uiState.interactionQueue + request)
        }
    }

    private fun completeInteraction(requestId: String) {
        val remaining = uiState.interactionQueue.filterNot { it.requestId == requestId }
        if (uiState.interaction?.requestId == requestId) {
            uiState = uiState.copy(
                interaction = remaining.firstOrNull(),
                interactionQueue = remaining.drop(1)
            )
        } else {
            uiState = uiState.copy(interactionQueue = remaining)
        }
    }

    fun clearMessage() {
        uiState = uiState.copy(snackbar = null, error = null)
    }

    override fun onConnectionState(state: GatewayConnectionState, error: String?) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            uiState = uiState.copy(
                connectionState = state,
                error = when {
                    error != null -> error
                    state == GatewayConnectionState.CONNECTED -> null
                    else -> uiState.error
                }
            )
        }
    }

    override fun onGatewayReady(payload: JSONObject) {
        // The server's Hermes skin: the app follows it, as Desktop does (Settings → Theme).
        com.nousresearch.hermesmobile.ui.ThemeStore.saveServerSkin(getApplication(), payload.optJSONObject("skin"))
        startLiveSessions()
        startGatewayApprovals()
        gatewayApprovalsPoke.trySend(Unit)
        // Whether the server's hermes-android plugin is older than this app needs (Settings says so).
        repository?.let { repo -> com.nousresearch.hermesmobile.update.AppUpdates.checkPlugin(getApplication(), repo.rest.currentConfig().id, repo) }
        viewModelScope.launch(Dispatchers.Main.immediate) {
        readyWaiter?.complete(Unit)
        uiState = uiState.copy(loading = false, error = null)
        repository?.rest?.currentConfig()?.let { persistActiveConfig(it.copy(selectedProfile = uiState.selectedProfile), true) }
        val current = uiState.activeChat
        val repo = repository ?: return@launch
        if (current == null) {
            refreshAll()
            return@launch
        }

        val storedId = current.storedSessionId
        val generation = navigationGeneration
        val transport = ++transportGeneration
        viewModelScope.launch {
            if (current.readOnly) {
                // A Kanban worker's transcript is never resumed (the gateway refuses it): reload the read-only view.
                runCatching { repo.readOnlySession(storedId, current.profile, current.title, current.source) }
                    .onSuccess { reloaded ->
                        val foreground = uiState.activeChat
                        if (transport == transportGeneration && repository === repo && generation == navigationGeneration && foreground?.storedSessionId == storedId) {
                            uiState = uiState.copy(activeChat = reloaded)
                        }
                    }
                    .onFailure { if (transport == transportGeneration && generation == navigationGeneration && repository === repo && uiState.connectionState == GatewayConnectionState.CONNECTED) uiState = uiState.copy(error = it.message) }
                if (transport == transportGeneration) refreshSessions()
                return@launch
            }
            beginChatOpen()
            runCatching { repo.resumeSession(storedId, current.profile, current.title) }
                .onSuccess { resumed ->
                    val foreground = uiState.activeChat
                    if (transport == transportGeneration && repository === repo && generation == navigationGeneration && foreground?.storedSessionId == storedId) {
                        resetStream(resumed.streamingText)
                        uiState = uiState.copy(
                            activeChat = resumed.copy(title = current.title, botChat = current.botChat, streamingText = "", model = sessionModelPins[current.runtimeSessionId]?.model ?: resumed.model, provider = sessionModelPins[current.runtimeSessionId]?.provider ?: resumed.provider, reasoningEffort = sessionModelPins[current.runtimeSessionId]?.reasoning ?: resumed.reasoningEffort),
                            tools = emptyList()
                        )
                        sessionModelPins.remove(current.runtimeSessionId)?.let { pin ->
                            sessionModelPins[resumed.runtimeSessionId] = pin.copy(ensureOnNextPrompt = true)
                        }
                        refreshSessionMeta()
                        if (!resumed.running) {
                            com.nousresearch.hermesmobile.push.PushDelivery.clearTurns(getApplication(), resumed.storedSessionId)
                            drainQueuedPrompt(resumed.runtimeSessionId)
                        }
                    }
                }
                .onFailure { if (transport == transportGeneration && generation == navigationGeneration && repository === repo && uiState.connectionState == GatewayConnectionState.CONNECTED) uiState = uiState.copy(error = it.message) }
            if (transport == transportGeneration) reconcileChatChange()
            if (transport == transportGeneration) refreshSessions()
        }
    }

    }

    override fun onServerRequest(request: ServerInteraction) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            when (request.method) {
                "approval" -> if (adoptWireApproval(request)) routeApproval(request)
                "clarify", "sudo", "secret", "vault.code", "vault.unlock_prompt", "vault.save_login" ->
                    enqueueInteraction(request)
                else ->
                    repository?.gateway?.reject(
                        request.requestId,
                        "Mobile client does not implement ${request.method}",
                        -32601
                    )
            }
        }
    }

    override fun onEvent(type: String, payload: JSONObject) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            // A turn started or ended in a chat that is not on screen: refresh the row dots now.
            if (type == "message.start" || type == "message.complete" || type == "approval.request" || type == "clarify.request") {
                val chat = uiState.activeChat
                if (chat == null || !payloadSessionMatches(payload, chat)) liveSessionsPoke.trySend(Unit)
            }
            if (type == "message.complete" && uiState.section == MainSection.BOTS) refreshBotActivitySoon()
            when (type) {
                "message.start" -> {
                    val chat = uiState.activeChat ?: return@launch
                    if (payloadSessionMatches(payload, chat)) {
                        callTurn("start")
                        uiState = uiState.copy(
                            activeChat = chat.copy(running = true),
                            reasoningText = "",
                            liveStatuses = uiState.liveStatuses.filter { it.status == "background" }
                        )
                    }
                }
                "skin.changed" -> com.nousresearch.hermesmobile.ui.ThemeStore.saveServerSkin(getApplication(), payload.optJSONObject("skin") ?: payload)
                "message.delta" -> handleMessageDelta(payload)
                "thinking.delta", "reasoning.delta", "reasoning.available" -> handleReasoningEvent(type, payload)
                "message.complete" -> { applyUsageEvent(payload); handleMessageComplete(payload) }
                "session.usage" -> applyUsageEvent(payload)
                "tool.start", "tool.generating", "tool.progress", "tool.complete" -> handleTool(type, payload)
                "status.update", "notification.show", "notification.clear", "background.complete",
                "review.summary", "browser.progress", "subagent.start", "subagent.progress", "subagent.complete" ->
                    handleLiveStatus(type, payload)
                "request.cancel" -> {
                    val id = payload.optString("id")
                    if (id.isNotBlank()) {
                        completeInteraction(id)
                        withdrawInlineApproval(id)
                    }
                }
                // Gateway-served wire: an approval answered anywhere (here, Desktop, its plugin twin, a timeout).
                "approval.settled" -> payload.optString("prompt_id").takeIf { it.isNotBlank() }?.let { id ->
                    settleWireApproval(id, payload.optString("session_id"))
                }
                com.nousresearch.hermesmobile.data.CanonicalWire.ANSWER_UNCONFIRMED -> unconfirmedWireAnswer(payload)
                "session.info" -> {
                    applyUsageEvent(payload)
                    val chat = uiState.activeChat ?: return@launch
                    if (payloadSessionMatches(payload, chat)) {
                        val pin = sessionModelPins[chat.runtimeSessionId]
                        val settled = chat.running && payload.has("running") && !payload.optBoolean("running")
                        uiState = uiState.copy(
                            activeChat = chat.copy(
                                model = pin?.model ?: payload.optString("model", chat.model),
                                provider = pin?.provider ?: payload.optString("provider", chat.provider),
                                reasoningEffort = pin?.reasoning?.takeIf { it.isNotBlank() }
                                    ?: payload.optString("reasoning_effort").ifBlank {
                                        payload.optString("reasoning").ifBlank { chat.reasoningEffort }
                                    },
                                running = payload.optBoolean("running", chat.running)
                            )
                        )
                        // Desktop drains on any busy→idle settle, not only on message.complete.
                        if (settled) { drainQueuedPromptSoon(chat.runtimeSessionId); callTurn("end") }
                    }
                }
                "session.created", "session.updated", "sessions.changed" -> refreshSessions()
                "profiles.changed" -> refreshProfiles()
                "cron.changed" -> refreshCron()
                "messaging.changed" -> viewModelScope.launch { refreshMessagingAndPairing() }
                "gateway.error", "error" ->
                    uiState = uiState.copy(error = payload.optString("message", payload.optString("error")))
            }
        }
    }

    private fun handleMessageDelta(payload: JSONObject) {
        val chat = uiState.activeChat ?: return
        if (!payloadSessionMatches(payload, chat)) return
        val delta = TranscriptText.visible(payload.opt("text")).ifEmpty { TranscriptText.visible(payload.opt("delta")) }
        // A delta can be only whitespace (some models stream the space before a word on its own): keep it.
        if (delta.isEmpty()) return

        callTurn("delta", delta)
        streamBuffer.append(delta)
        if (!chat.running) uiState = uiState.copy(activeChat = chat.copy(running = true))
        if (streamFlushJob?.isActive != true) {
            streamFlushJob = viewModelScope.launch {
                delay(STREAM_FLUSH_MS)
                streamingText = streamBuffer.toString()
            }
        }
    }

    private fun handleReasoningEvent(type: String, payload: JSONObject) {
        val chat = uiState.activeChat ?: return
        if (!payloadSessionMatches(payload, chat)) return
        val text = TranscriptText.reasoningDelta(payload.opt("text"))
            .ifBlank { TranscriptText.reasoningDelta(payload.opt("delta")) }
            .ifBlank { TranscriptText.reasoningDelta(payload.opt("reasoning")) }
        if (text.isBlank()) return
        uiState = uiState.copy(
            reasoningText = if (type.endsWith(".delta")) uiState.reasoningText + text else text
        )
    }

    private fun handleMessageComplete(payload: JSONObject) {
        val chat = uiState.activeChat ?: return
        if (!payloadSessionMatches(payload, chat)) return

        streamFlushJob?.cancel()
        val completed = TranscriptText.visible(payload.opt("text"))
            .ifBlank { TranscriptText.visible(payload.opt("content")) }
            .ifBlank { streamBuffer.toString() }
            .ifBlank { streamingText }
        // A reply that came whole (no deltas) is read out from its final text; then the call's turn ends.
        if (streamBuffer.isEmpty() && completed.isNotBlank()) callTurn("delta", completed)
        callTurn("end")

        // The model pin only fences the model-switch/first-turn race. Once that
        // turn completes, subsequent session.info events are authoritative again
        // so changes made from Desktop/another client are visible on Mobile.
        sessionModelPins.remove(chat.runtimeSessionId)

        val liveRow = if (completed.isBlank()) emptyList() else listOf(
            ChatMessage(
                role = "assistant",
                content = completed,
                reasoning = uiState.reasoningText,
                live = true,
                timestamp = System.currentTimeMillis() / 1000
            )
        )
        resetStream()
        uiState = uiState.copy(
            activeChat = chat.copy(messages = chat.messages + liveRow, running = false, streamingText = ""),
            reasoningText = "",
            liveStatuses = uiState.liveStatuses.filter { it.status == "background" }
        )
        refreshActiveTailSoon(chat.storedSessionId, chat.profile)
        refreshSessions()
        refreshSessionMeta()
        drainQueuedPromptSoon(chat.runtimeSessionId)
    }

    private fun handleTool(type: String, payload: JSONObject) {
        val chat = uiState.activeChat ?: return
        if (!payloadSessionMatches(payload, chat)) return

        val id = payload.optString("tool_id").ifBlank {
            payload.optString("tool_call_id").ifBlank {
                payload.optString("id").ifBlank {
                    payload.optString("name") + ":" + payload.optString("tool_name")
                }
            }
        }
        val name = payload.optString("tool_name").ifBlank { payload.optString("name", "Tool") }
        val status = when (type) {
            "tool.start", "tool.progress" -> "running"
            "tool.generating" -> "generating"
            else -> if (payload.optString("error").isNotBlank()) "error" else "done"
        }
        val detail = payload.optString("preview")
            .ifBlank { payload.optString("message") }
            .ifBlank { payload.optString("context") }

        val activity = ToolActivity(id = id, name = name, status = status, detail = detail)
        val rest = uiState.tools.filterNot { it.id == id }
        val artifacts = if (type == "tool.complete" && status == "done") {
            (uiState.artifactSuggestions + artifactSuggestionsFrom(payload, name))
                .distinctBy { it.path }
                .takeLast(20)
        } else uiState.artifactSuggestions
        uiState = uiState.copy(tools = (rest + activity).takeLast(12), artifactSuggestions = artifacts)
    }

    private fun handleLiveStatus(type: String, payload: JSONObject) {
        val chat = uiState.activeChat ?: return
        if (!payloadSessionMatches(payload, chat)) return
        val id = payload.optString("id").ifBlank {
            payload.optString("task_id").ifBlank { payload.optString("subagent_id").ifBlank { type } }
        }
        if (type == "notification.clear") {
            uiState = uiState.copy(liveStatuses = uiState.liveStatuses.filterNot { it.id == id || it.id == type })
            return
        }
        if (type == "status.update") {
            // Desktop only surfaces compaction from these; the rest are status-bar echoes
            // that, with no title, used to show up as a bare "Update" row.
            val kind = payload.optString("kind")
            val text = payload.optString("text").trim()
            val rows = uiState.liveStatuses.filterNot { it.id == type }
            uiState = uiState.copy(liveStatuses = when (kind) {
                "compacting", "compressing" -> (rows + LiveTaskStatus(type, text.ifBlank { kind.replaceFirstChar { it.uppercase() } })).takeLast(8)
                else -> rows
            })
            return
        }
        val label = payload.optString("title")
            .ifBlank { payload.optString("status") }
            .ifBlank { payload.optString("name") }
            .ifBlank { type.substringAfterLast('.').replaceFirstChar { it.uppercase() } }
        val detail = payload.optString("message")
            .ifBlank { payload.optString("detail") }
            .ifBlank { payload.optString("preview") }
        val done = type.endsWith(".complete") || type == "background.complete" || type == "review.summary"
        val activity = LiveTaskStatus(id, label, detail, if (done) "done" else if (type.startsWith("background")) "background" else "running")
        val rows = uiState.liveStatuses.filterNot { it.id == id }
        uiState = uiState.copy(liveStatuses = (rows + activity).takeLast(8))
    }

    private fun artifactSuggestionsFrom(payload: JSONObject, toolName: String): List<ArtifactSuggestion> {
        val matches = com.nousresearch.hermesmobile.data.ToolArtifacts.from(toolName, payload.optJSONObject("args"), payload.opt("result"))
        return matches.filter(com.nousresearch.hermesmobile.data.ToolArtifacts::previewable).take(8).map { path ->
            val name = path.substringAfterLast('/').ifBlank { "artifact" }
            val ext = name.substringAfterLast('.', "").lowercase()
            ArtifactSuggestion(
                path = path,
                name = name,
                kind = when (ext) {
                    "png", "jpg", "jpeg", "webp", "gif" -> "image"
                    "pdf" -> "pdf"
                    else -> "file"
                },
                sourceTool = toolName
            )
        }
    }

    /**
     * Live context ring: the gateway pushes `session.usage` every second while a turn runs and the
     * final figures on `message.complete`. A snapshot taken before the first API call has no window
     * yet, so it keeps the last known one instead of blanking the ring.
     */
    private fun applyUsageEvent(payload: JSONObject) {
        val chat = uiState.activeChat ?: return
        if (!payloadSessionMatches(payload, chat)) return
        val usage = SessionUsage.fromEvent(payload) ?: return
        val previous = uiState.sessionUsage
        val merged = if (usage.contextLimit == 0L && previous != null && previous.contextLimit > 0L) {
            usage.copy(contextUsed = previous.contextUsed, contextLimit = previous.contextLimit, contextEstimated = previous.contextEstimated)
        } else usage
        if (merged != previous) uiState = uiState.copy(sessionUsage = merged)
    }

    private fun payloadSessionMatches(payload: JSONObject, chat: ActiveChat): Boolean {
        val sid = payload.optString("session_id")
        return sid.isBlank() || sid == chat.runtimeSessionId || sid == chat.storedSessionId
    }

    private fun refreshActiveTailSoon(storedId: String, profile: String, replace: Boolean = false) {
        val repo = repository ?: return
        viewModelScope.launch {
            delay(250)
            runCatching {
                repo.rest.sessionMessagesPage(storedId, profile, limit = 120, offset = 0, order = "latest")
            }.onSuccess { page ->
                val current = uiState.activeChat
                if (current?.storedSessionId != storedId || current.profile != profile) return@onSuccess
                val merged = if (replace) graftDurableTail(emptyList(), page.messages).ifEmpty { current.messages }
                    .let { durable -> durable + current.messages.filter { live -> live.live && live.rowId == null &&
                        durable.none { it.role == live.role && it.content == live.content } } }
                    else graftDurableTail(current.messages, page.messages)
                uiState = uiState.copy(
                    activeChat = current.copy(
                        messages = merged,
                        hasOlderMessages = if (replace) page.hasOlder else current.hasOlderMessages || page.hasOlder,
                        olderOffset = if (replace) page.returned else maxOf(current.olderOffset, page.returned)
                    )
                )
            }
        }
    }

    private fun mergeMessagePages(older: List<ChatMessage>, newer: List<ChatMessage>): List<ChatMessage> {
        val seen = HashSet<String>()
        return (older + newer).filter { message ->
            val key = message.rowId?.let { "row:$it" } ?: message.stableKey
            seen.add(key)
        }
    }

    private fun graftDurableTail(current: List<ChatMessage>, tail: List<ChatMessage>): List<ChatMessage> {
        if (tail.isEmpty()) return current
        val tailIds = tail.mapNotNull { it.rowId }.toSet()
        val minTailId = tailIds.minOrNull()
        val preservedOlder = current.filter { message ->
            val row = message.rowId
            row != null && row !in tailIds && (minTailId == null || row < minTailId)
        }
        val optimistic = current.filter { message ->
            message.rowId == null && message.live && (
                message.role == "user" && tail.none { it.role == "user" && it.content == message.content } ||
                    message.role == "assistant" && tail.none { it.role == "assistant" && it.content == message.content }
                )
        }
        return mergeMessagePages(preservedOlder, tail + optimistic)
    }

    private fun resetStream(seed: String = "") {
        streamFlushJob?.cancel()
        streamFlushJob = null
        streamBuffer.setLength(0)
        if (seed.isNotBlank()) streamBuffer.append(seed)
        streamingText = seed
    }

    override fun onCleared() {
        pendingTalk.drop()
        persistCurrentComposerNow()
        // The outbox outlives this ViewModel (sends still going out settle themselves in it); it stops calling us.
        if (outbox.onChange == onOutboxChange) outbox.onChange = null
        if (outbox.onWriteFailed == onOutboxWriteFailed) outbox.onWriteFailed = null
        readyWaiter?.cancel()
        streamFlushJob?.cancel()
        sessionSearchJob?.cancel()
        composerSaveJob?.cancel()
        repository?.gateway?.close()
        repository = null
        super.onCleared()
    }

    // Last initializer of the class: every member the chat-change reconcile uses is set from here on.
    init {
        chatChangeArmed = true
        reconcileChatChange()
    }

    companion object {
        /** How long the call button waits for the GPT-Live status before it places the chained call. */
        private const val LIVE_STATUS_TIMEOUT_MS = 4_000L
        /** Opening a room: live tail window, and the most a saved tail may lag before it is dropped (4 pages x 500 on the first sync). */
        private const val GROUP_TAIL_WINDOW = 400L
        private const val GROUP_CACHE_MAX_GAP = 1_500L
        private const val LIVE_SESSIONS_POLL_MS = 4_000L
        /** The gateway's refusal of `session.resume` for a Kanban worker's transcript (tui_gateway `_resume_guard`). */
        private const val KANBAN_RESUME_REFUSED = 4132
        /** The page the app opens on and back returns to: the bots (bot-first home). */
        val START_SECTION = MainSection.BOTS
        /** Avatars are re-fetched on entering the bots page at most this often. */
        private const val AVATAR_FENCE_MS = 5 * 60_000L
        /** Routines tab: a background read at most this often (the tab's refresh button forces one). */
        private const val ROUTINE_REFRESH_MS = 3 * 60_000L
        private const val ROUTINE_PAGE = 200
        /** First read of a busy chat (Ezra: ~1,500 rows a day and a half) stops after this many pages. */
        private const val ROUTINE_MAX_PAGES = 12
        private const val NAV_SECTION = "nav.section"
        private const val NAV_SESSION = "nav.session"
        private const val NAV_PROFILE = "nav.profile"
        private const val NAV_TITLE = "nav.title"
        private const val NAV_SOURCE = "nav.source"
        private const val SESSION_PAGE_SIZE = 80
        private const val STREAM_FLUSH_MS = 32L
        private const val MAX_AVATAR_CACHE_ITEMS = 32
        /** Desktop's LARGE_PASTE_ATTACHMENT_THRESHOLD. */
        private const val LARGE_PASTE_CHARS = 3_000
        private const val MAX_COMPOSER_ATTACHMENTS = 6
        private const val MAX_ATTACHMENT_BYTES = 25L * 1024L * 1024L
        private const val SESSION_BUSY_RETRY_MS = 6_000L
        private const val SESSION_BUSY_RETRY_INTERVAL_MS = 150L
        private const val QUEUE_HANDOFF_MS = 10_000L
        /** How long Edit waits for the new address to answer /api/status before saying it is unreachable. */
        private const val CONNECTION_EDIT_PROBE_MS = 15_000L
    }
}
