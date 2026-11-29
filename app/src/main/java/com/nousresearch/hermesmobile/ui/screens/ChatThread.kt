package com.nousresearch.hermesmobile.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.nousresearch.hermesmobile.CommandOutput
import com.nousresearch.hermesmobile.R
import com.nousresearch.hermesmobile.data.*
import com.nousresearch.hermesmobile.features.VoiceActions
import com.nousresearch.hermesmobile.ui.components.*
import com.nousresearch.hermesmobile.ui.theme.HermesMono
import com.nousresearch.hermesmobile.ui.theme.hermes
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Max width of the transcript and composer column on tablets and foldables. */
private val ReadableWidth = 820.dp

/** Callbacks of the open conversation; grouped so ChatScreen stays readable. */
internal class ChatThreadActions(
    val onLoadOlderMessages: () -> Unit,
    val onDraftChange: (String) -> Unit,
    val onAttach: (List<Uri>) -> Unit,
    val onRemoveAttachment: (String) -> Unit,
    val onRemoveQueued: (String) -> Unit,
    val onUpdateQueued: (String, String) -> Boolean,
    val onMoveQueued: (String, Int) -> Unit,
    val onClearQueue: () -> Unit,
    val onSwitchModel: (SessionModelChoice, String) -> Unit,
    val onSetReasoning: (String) -> Unit,
    val onRefreshSessionMeta: () -> Unit,
    val onSend: (String) -> Unit,
    val onStop: () -> Unit,
    val onSteer: (String) -> Unit,
    val onRetry: () -> Unit,
    val onBranch: () -> Unit,
    val onApplySlash: (SlashCompletion) -> Unit,
    val onDismissCommandOutput: () -> Unit,
    val onBack: () -> Unit,
    val onOpen: (HermesSession) -> Unit,
    val onNew: (String, String) -> Unit,
    val onOpenArtifact: (String) -> Unit,
    val onContext: () -> Unit,
    /** Edits a sent message: sending it rewinds the chat to that turn, as in Desktop. */
    val onEditMessage: (ChatMessage) -> Unit,
    val onCancelEdit: () -> Unit,
    val onConfirmEdit: (Boolean) -> Unit,
    /** A Kanban worker's transcript is read-only; the banner opens the board only while Kanban is available. */
    val onOpenKanban: (() -> Unit)?,
    /** Send again: a waiting message that was not sent, or may not have been (the outbox keeps it until you choose). */
    val onRetryQueued: (String) -> Unit = {}
)

@Composable
internal fun ChatThread(
    chat: ActiveChat,
    sessions: List<HermesSession>,
    profiles: List<HermesProfile>,
    streamingText: String,
    loadingOlderMessages: Boolean,
    tools: List<ToolActivity>,
    draft: String,
    attachments: List<ComposerAttachment>,
    queuedPrompts: List<QueuedPrompt>,
    reasoningText: String,
    liveStatuses: List<LiveTaskStatus>,
    artifactSuggestions: List<ArtifactSuggestion>,
    voiceControls: @Composable (@Composable (VoiceActions?) -> Unit) -> Unit,
    sessionModelChoices: List<SessionModelChoice>,
    sessionUsage: SessionUsage?,
    modelOptionsLoading: Boolean,
    slashPalette: SlashPalette,
    commandOutput: CommandOutput?,
    actions: ChatThreadActions,
    twoPane: Boolean = false,
    bot: BotChatHeader? = null
) {
    val conversationIdentity = ChatConversationIdentity.from(chat)
    var showModelDialog by remember(conversationIdentity) { mutableStateOf(false) }
    var editQueueItem by remember(conversationIdentity) { mutableStateOf<QueuedPrompt?>(null) }
    var showSwitcher by remember { mutableStateOf(false) }
    var showArtifacts by remember { mutableStateOf(false) }
    val attachmentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) actions.onAttach(uris)
    }
    val takePhoto = rememberTakePhoto { actions.onAttach(listOf(it)) }
    // Reverse layout: index 0 is the bottom lane, so a fresh state already rests on the
    // latest message. See ChatScrollPolicy.kt for why there is no follow scroll.
    val state = key(conversationIdentity) { rememberLazyListState() }
    // Running tools (and failed ones, still shown while the turn runs) join the live turn's activity row, as in Desktop,
    // instead of a second pill below it.
    val liveTools = if (chat.running) tools.filter { it.status in setOf("running", "generating", "error") } else emptyList()
    val timeline = remember(chat.messages, streamingText, reasoningText, liveTools) {
        // Silent replies ([SILENT], NO_REPLY) and their turn's tool pill are not drawn (QuietChat; display only).
        chatTimeline(com.nousresearch.hermesmobile.data.QuietChat.hideSilent(chat.messages + (if (streamingText.isNotBlank() || reasoningText.isNotBlank())
            listOf(ChatMessage(role = "assistant", content = streamingText, reasoning = reasoningText, live = true)) else emptyList()) +
            liveTools.map { ChatMessage(role = "tool", content = it.detail, toolName = it.name, live = true, liveStatus = it.status) }))
    }
    val displayRows = remember(timeline) { chatDisplayRows(timeline) }
    // Answered approval cards (kept on this phone), by the key of the row each one follows.
    val answeredAfter = remember(displayRows, bot?.approvals) {
        val cards = bot?.approvals.orEmpty()
        val at = com.nousresearch.hermesmobile.data.ApprovalCards.anchors(cards, displayRows.map { it.epochTime() })
        cards.filter { (at[it.requestId] ?: -1) >= 0 }.groupBy { displayRows[at.getValue(it.requestId)].key }
    }
    val entries = remember(displayRows, chat.hasOlderMessages) {
        reverseChatEntries(displayRows, chat.hasOlderMessages) { it.key }
    }
    val messageKeys = remember(timeline) { timeline.filterIsInstance<ChatTimelineItem.Message>().map { it.key } }
    val turnEnds = remember(displayRows, chat.running) {
        assistantTurnEnds(
            displayRows,
            key = { it.key },
            role = { row ->
                when ((row.entry as? ChatTimelineItem.Message)?.message?.role) {
                    "user" -> TurnRole.USER
                    "assistant" -> TurnRole.ASSISTANT
                    else -> TurnRole.OTHER
                }
            },
            actionable = { row ->
                val message = (row.entry as? ChatTimelineItem.Message)?.message
                message != null && !message.live && message.content.isNotBlank() && message.displayKind.isBlank()
            },
            newestTurnOpen = chat.running
        )
    }
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val mentionQuery = remember(draft) { Regex("(?:^|\\s)@([A-Za-z0-9._:-]*)$").find(draft)?.groupValues?.getOrNull(1) }
    val mentionCandidates = remember(profiles, chat.profile, mentionQuery) {
        val q = mentionQuery?.lowercase() ?: return@remember emptyList()
        profiles.filter { it.isBot && it.name != chat.profile }
            .map { it to if (it.name == "default") "hermes" else it.name }
            .filter { (profile, handle) -> handle.lowercase().startsWith(q) || profile.label.lowercase().startsWith(q) }
            .take(8)
    }

    val atLatest by remember(state) { derivedStateOf { isAtLatest(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset) } }
    val jumpThresholdPx = with(density) { 48.dp.roundToPx() }
    val showJump by remember(state, jumpThresholdPx) {
        derivedStateOf { shouldShowJumpToLatest(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset, jumpThresholdPx) }
    }
    // Newest message when the reader left the bottom; drives the "new messages" badge.
    var unseenBaseline by remember(conversationIdentity) { mutableStateOf<Any?>(null) }
    LaunchedEffect(atLatest, conversationIdentity) {
        unseenBaseline = if (atLatest) null else unseenBaseline ?: messageKeys.lastOrNull()
    }
    val unseen = unseenMessageCount(atLatest, unseenBaseline, messageKeys)

    // Infinite history: page older messages in as the reader nears the top.
    val hasOlder by rememberUpdatedState(chat.hasOlderMessages)
    val loadingOlder by rememberUpdatedState(loadingOlderMessages)
    val loadOlder by rememberUpdatedState(actions.onLoadOlderMessages)
    LaunchedEffect(state) {
        snapshotFlow {
            val info = state.layoutInfo
            shouldLoadOlder(info.visibleItemsInfo.lastOrNull()?.index, info.totalItemsCount, hasOlder, loadingOlder)
        }.distinctUntilChanged().collect { if (it) loadOlder() }
    }

    // A gentle tick when a long turn finishes, so the phone can be put down while Hermes works.
    var turnStartedAt by remember(conversationIdentity) { mutableLongStateOf(0L) }
    LaunchedEffect(chat.running, conversationIdentity) {
        val now = System.currentTimeMillis()
        if (chat.running) turnStartedAt = now
        else {
            if (turnStartedAt > 0L && now - turnStartedAt >= 12_000L) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            turnStartedAt = 0L
        }
    }

    fun jumpToLatest() {
        scope.launch {
            // Long jumps snap first so the animation stays short.
            if (state.firstVisibleItemIndex > 12) state.scrollToItem(6)
            state.animateScrollToItem(0)
        }
    }
    // After a send, keep snapping to the newest row for a moment while the new message and the first reply row lay out.
    var pinTick by remember(conversationIdentity) { mutableIntStateOf(0) }
    var pinActive by remember(conversationIdentity) { mutableStateOf(false) }
    LaunchedEffect(pinTick) {
        if (pinTick > 0) { pinActive = true; state.scrollToItem(0); kotlinx.coroutines.delay(2500); pinActive = false }
    }
    LaunchedEffect(entries.size) { if (pinActive) state.scrollToItem(0) }
    // A tapped routine notice: land on that message (newest match), once. Not found in the loaded page: stay at the latest.
    val pushAnchor = PushAnchor.pending(room = false)
    LaunchedEffect(conversationIdentity, pushAnchor, entries.size) {
        val anchor = pushAnchor ?: return@LaunchedEffect
        val idx = entries.indexOfFirst { entry ->
            val message = ((entry as? ChatListEntry.Row)?.row?.entry as? ChatTimelineItem.Message)?.message
            message != null && message.role == "assistant" && com.nousresearch.hermesmobile.data.RoutinePosts.holdsAnchor(message.content, anchor.text)
        }
        if (idx >= 0) { state.scrollToItem(idx); PushAnchor.clear() }
    }
    val send: (String) -> Unit = send@{ text ->
        if (SlashCommands.local(text) == LocalSlash.MODEL) {
            actions.onDraftChange("")
            actions.onRefreshSessionMeta()
            showModelDialog = true
            return@send
        }
        actions.onSend(text)
        // Sending is the one moment we always re-pin the reader to the latest message.
        state.requestScrollToItem(0)
        pinTick++
    }
    val copy: (String) -> Unit = { text ->
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        scope.launch { clipboard.setClipEntry(android.content.ClipData.newPlainText("Hermes", text).toClipEntry()) }
    }
    val share: (String) -> Unit = { text ->
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            .putExtra(Intent.EXTRA_SUBJECT, chat.title)
        runCatching { context.startActivity(Intent.createChooser(send, null)) }
    }

    // A voice note is being recorded in the bot composer: the bot header says "Listening…" (2b mock).
    var listening by remember(conversationIdentity) { mutableStateOf(false) }
    voiceControls { voice ->
        Column(Modifier.fillMaxSize().imePadding()) {
            // A bot's one chat: the bot is the header (tap = its details); no session switcher, no new chat.
            if (bot != null) BotChatTopBar(bot, chat.running, listening = listening, showBack = !twoPane, onBack = actions.onBack)
            else ChatThreadTopBar(
                chat = chat,
                artifactCount = artifactSuggestions.size,
                showBack = !twoPane,
                onBack = actions.onBack,
                onSwitcher = { showSwitcher = true },
                onArtifacts = { showArtifacts = true },
                onNewChat = { actions.onNew(chat.profile, "") },
                // An empty chat is already a new one: the button stays, greyed out, so the header doesn't shift.
                newChatEnabled = displayRows.isNotEmpty() || chat.hasOlderMessages || chat.running,
                // Before the first message the profile can still change: that opens a fresh chat in the other one.
                profiles = if (displayRows.isEmpty() && !chat.hasOlderMessages && !chat.running) profiles else emptyList(),
                onProfile = { actions.onNew(it, chat.title) }
            )

            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                // Desktop keeps a readable column on wide screens; the list still scrolls edge to edge.
                val sideGutter = ((maxWidth - ReadableWidth) / 2).coerceAtLeast(0.dp)
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = state,
                    reverseLayout = true,
                    verticalArrangement = Arrangement.Top,
                    contentPadding = PaddingValues(start = sideGutter, end = sideGutter, top = 8.dp)
                ) {
                    items(entries, key = { it.key }, contentType = { entry ->
                        when (entry) {
                            ChatListEntry.Bottom -> 0
                            ChatListEntry.Older -> 1
                            is ChatListEntry.Row -> if (entry.row.dayMillis != null) 2 else 3
                        }
                    }) { entry ->
                        when (entry) {
                            ChatListEntry.Bottom -> Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                                // A waiting approval is always at the newest point of the chat.
                                if (bot != null) bot.approvals.filter { it.state == com.nousresearch.hermesmobile.data.ApprovalCards.State.PENDING }.forEach { card ->
                                    key(card.requestId) { InlineApprovalCard(card, bot.profile.label, { choice -> bot.onApproval(card.requestId, choice) }) }
                                }
                                LiveStatusLane(liveStatuses)
                                ArtifactLane(artifactSuggestions, actions.onOpenArtifact)
                                QueueLane(
                                    queuedPrompts = queuedPrompts,
                                    onEdit = { editQueueItem = it },
                                    onRemove = actions.onRemoveQueued,
                                    onMove = actions.onMoveQueued,
                                    onClear = actions.onClearQueue,
                                    onRetry = actions.onRetryQueued
                                )
                                val noteActions = LocalChatVoiceNoteActions.current
                                if (noteActions != null) noteActions.pendingVoice.filter { it.roomId == "chat:${chat.storedSessionId}" }.forEach { note ->
                                    key(note.id) {
                                        PendingVoiceBubble(note, { noteActions.onVoiceRetry(note.id) }, { noteActions.onVoiceAudioOnly(note.id) }, { noteActions.onVoiceDiscard(note.id) }, chatStyle = true)
                                    }
                                }
                            }
                            ChatListEntry.Older -> Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                if (loadingOlderMessages) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                else TextButton(onClick = actions.onLoadOlderMessages) { Text(stringResource(R.string.ui_bf2424a0ba)) }
                            }
                            is ChatListEntry.Row -> Column {
                                ChatTranscriptRow(
                                    row = entry.row,
                                    turnEnd = entry.row.key in turnEnds.keys,
                                    canRetry = entry.row.key == turnEnds.retryKey && !chat.running,
                                    readOnly = chat.readOnly,
                                    voice = voice,
                                    botName = bot?.profile?.label ?: chat.profile,
                                    onEdit = actions.onEditMessage,
                                    onCopy = copy,
                                    onShare = share,
                                    onRetry = actions.onRetry,
                                    onBranch = actions.onBranch
                                )
                                // Answered approvals sit under the last message before they were asked.
                                if (bot != null) answeredAfter[entry.row.key]?.forEach { card ->
                                    key(card.requestId) { InlineApprovalCard(card, bot.profile.label, { choice -> bot.onApproval(card.requestId, choice) }) }
                                }
                            }
                        }
                    }
                }
                // Above the (empty) transcript, which would otherwise take every touch meant for the pills.
                if (displayRows.isEmpty() && !chat.hasOlderMessages) {
                    ChatIntro(chat, onSuggestion = { actions.onDraftChange(it) })
                }
                JumpToLatestButton(
                    visible = showJump,
                    unseen = unseen,
                    onClick = ::jumpToLatest,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)
                )
            }

            Column(Modifier.widthIn(max = ReadableWidth).align(Alignment.CenterHorizontally)) {
            // Messages waiting for the gateway's turn (t_cde1eeab): why, and when the turn waits on you, a jump to the card.
            TurnWaitBanner(
                com.nousresearch.hermesmobile.data.OwnerRefusal.banner(
                    queuedPrompts,
                    approvalWaiting = bot?.approvals?.any { it.state == com.nousresearch.hermesmobile.data.ApprovalCards.State.PENDING } == true,
                    bot = bot?.profile?.label
                ),
                onShow = ::jumpToLatest
            )
            if (SlashCommands.query(draft) != null) SlashSuggestions(slashPalette, actions.onApplySlash)
            MentionSuggestions(mentionCandidates) { handle ->
                val at = draft.lastIndexOf('@')
                actions.onDraftChange(if (at >= 0) draft.substring(0, at) + "@$handle " else "$draft @$handle ")
            }
            chat.editing?.let { editing ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Edit, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.i18n_edit_banner), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary)
                    TextButton(onClick = actions.onCancelEdit) { Text(stringResource(R.string.a14_cancel)) }
                }
                if (editing.confirming) AlertDialog(
                    onDismissRequest = { actions.onConfirmEdit(false) },
                    title = { Text(stringResource(R.string.i18n_edit_restore_title)) },
                    text = { Text(stringResource(R.string.i18n_edit_restore_body)) },
                    confirmButton = {
                        TextButton(onClick = { actions.onConfirmEdit(true) }) {
                            Text(stringResource(R.string.i18n_edit_restore_confirm), color = MaterialTheme.colorScheme.error)
                        }
                    },
                    dismissButton = { TextButton(onClick = { actions.onConfirmEdit(false) }) { Text(stringResource(R.string.a14_cancel)) } }
                )
            }
            if (chat.readOnly) KanbanReadOnlyBanner(onOpenBoard = actions.onOpenKanban)
            else ChatComposer(
                chat = chat,
                draft = draft,
                attachments = attachments,
                voice = voice,
                sessionUsage = sessionUsage,
                onDraftChange = actions.onDraftChange,
                onRemoveAttachment = actions.onRemoveAttachment,
                onAttach = { attachmentLauncher.launch(arrayOf("*/*")) },
                onTakePhoto = takePhoto,
                onModel = { actions.onRefreshSessionMeta(); showModelDialog = true },
                onContext = actions.onContext,
                onSend = send,
                onStop = actions.onStop,
                onSteer = actions.onSteer,
                botName = bot?.profile?.label,
                onRecordingChange = { listening = it }
            )
            }
        }
    }

    if (showSwitcher) {
        SwitchSessionSheet(
            chat = chat,
            sessions = sessions,
            onDismiss = { showSwitcher = false },
            onOpen = { showSwitcher = false; actions.onOpen(it) },
            onNewChat = { showSwitcher = false; actions.onNew(chat.profile, "") },
            onAllSessions = { showSwitcher = false; actions.onBack() }
        )
    }
    if (showArtifacts) {
        ArtifactsSheet(
            artifacts = artifactSuggestions,
            onDismiss = { showArtifacts = false },
            onOpen = { showArtifacts = false; actions.onOpenArtifact(it) }
        )
    }
    if (showModelDialog) {
        ModelReasoningDialog(
            chat = chat,
            choices = sessionModelChoices,
            loading = modelOptionsLoading,
            onDismiss = { showModelDialog = false },
            onSwitch = { choice, reasoning ->
                actions.onSwitchModel(choice, reasoning)
                showModelDialog = false
            },
            onReasoning = actions.onSetReasoning
        )
    }
    editQueueItem?.let { item ->
        QueueEditDialog(item = item, onDismiss = { editQueueItem = null }) { value ->
            // Not saved on the phone: the dialog stays open with your text, and the chat says so.
            if (actions.onUpdateQueued(item.id, value)) editQueueItem = null
        }
    }
    commandOutput?.let { output -> CommandOutputSheet(output, onCopy = copy, onDismiss = actions.onDismissCommandOutput) }
}

@Composable
private fun ChatTranscriptRow(
    row: ChatDisplayRow,
    turnEnd: Boolean,
    canRetry: Boolean,
    readOnly: Boolean,
    voice: VoiceActions?,
    botName: String,
    onEdit: (ChatMessage) -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onRetry: () -> Unit,
    onBranch: () -> Unit
) {
    row.dayMillis?.let { DaySeparatorRow(dayLabel(it)); return }
    when (val entry = row.entry) {
        is ChatTimelineItem.Message -> {
            val message = entry.message
            // Staff -> bot messages (ping-ezra, bot DMs, board notices): one thin line; tapping it draws the ordinary
            // bubble below (files, edit, copy), since the fold is a guess from the text (Shomer t_d5e6afa5).
            val note = com.nousresearch.hermesmobile.data.QuietChat.staffNote(message)
            var noteOpen by androidx.compose.runtime.saveable.rememberSaveable(message.stableKey) { mutableStateOf(false) }
            if (note != null) {
                StaffNoteRow(com.nousresearch.hermesmobile.data.QuietChat.label(note, botName)) { noteOpen = !noteOpen }
                if (!noteOpen) return
            }
            val copyable = message.role == "user" && message.content.isNotBlank()
            // A read-only transcript (a Kanban worker's) cannot be edited, retried or branched; copy and share stay.
            val editable = copyable && !readOnly
            // The gateway's agent-wake copy of a routine run (display_kind internal_notification, not Tzvi's words):
            // one line like a routine result; tapping it draws the ordinary bubble under it (Routines tab, 2026-11-18).
            val wake = com.nousresearch.hermesmobile.data.RoutineFeed.wake(message)
                ?.takeIf { !com.nousresearch.hermesmobile.data.RoutineFeed.isRelay(it.first) }
            if (wake != null) {
                var wakeOpen by androidx.compose.runtime.saveable.rememberSaveable(message.stableKey + ":wake") { mutableStateOf(false) }
                RoutineFoldRow(wake.first, androidx.compose.ui.res.stringResource(R.string.routines_wake, botName), com.nousresearch.hermesmobile.data.RoutineFeed.Kind.NEWS,
                    message.timestamp, wakeOpen) { wakeOpen = !wakeOpen }
                if (!wakeOpen) return
            }
            // A routine's result (plugin patch) folds to one line (name · status · time); tapping it opens the post.
            val routine = message.role == "assistant" && com.nousresearch.hermesmobile.data.RoutinePosts.hasRoutine(message.content)
            Column {
                if (routine) com.nousresearch.hermesmobile.data.RoutinePosts.parts(message.content).forEach { part ->
                    if (part.routine == null) ChatMessageBubble(message.copy(content = part.text))
                    else {
                        val fold = com.nousresearch.hermesmobile.data.RoutineFeed.fold(part.routine, part.text)
                        var partOpen by androidx.compose.runtime.saveable.rememberSaveable(message.stableKey + ":" + part.id) { mutableStateOf(false) }
                        if (fold != null) RoutineFoldRow(fold.name, routineFoldStatus(fold), fold.kind, message.timestamp, partOpen) { partOpen = !partOpen }
                        if (fold == null || partOpen) com.nousresearch.hermesmobile.ui.components.RoutinePostCard(part.routine) {
                            ChatMessageBubble(message.copy(content = com.nousresearch.hermesmobile.data.RoutineFeed.body(part.text), reasoning = ""))
                        }
                    }
                }
                else ChatMessageBubble(
                    message,
                    onEdit = if (editable) ({ onEdit(message) }) else null,
                    onCopy = if (copyable) ({ onCopy(message.content) }) else null
                )
                if (turnEnd) AssistantActions(com.nousresearch.hermesmobile.data.RoutinePosts.plain(message.content), canRetry, readOnly, voice, onCopy, onShare, onRetry, onBranch)
            }
        }
        is ChatTimelineItem.Activity -> ChatActivityBlock(entry.steps)
        null -> {}
    }
}

/** The status words after a folded routine's name: "failed", "3 need you", "needs you", or none. */
@Composable
private fun routineFoldStatus(fold: RoutineFeed.Fold): String = when {
    fold.kind == RoutineFeed.Kind.FAILED -> stringResource(R.string.routines_fold_failed)
    fold.questions > 0 -> pluralStringResource(R.plurals.routines_fold_questions, fold.questions, fold.questions)
    fold.kind == RoutineFeed.Kind.ASKS -> stringResource(R.string.routines_fold_needs)
    else -> ""
}

/**
 * A routine result folded to one line in its bot's chat (Nova R7): clock, name, status, time; red when it failed,
 * orange when it asks something. Tap toggles the full post under it; nothing is hidden for good.
 */
@Composable
private fun RoutineFoldRow(name: String, status: String, kind: RoutineFeed.Kind, timestamp: Long, open: Boolean, onToggle: () -> Unit) {
    val red = if (MaterialTheme.hermes.isDark) com.nousresearch.hermesmobile.ui.theme.HermesTokens.Danger else com.nousresearch.hermesmobile.ui.theme.HermesTokens.DangerLight
    val orange = com.nousresearch.hermesmobile.ui.theme.HermesTokens.Orange
    val (border, fill) = when (kind) {
        RoutineFeed.Kind.FAILED -> red.copy(alpha = .4f) to MaterialTheme.hermes.redTint
        RoutineFeed.Kind.ASKS -> orange.copy(alpha = .45f) to MaterialTheme.colorScheme.surfaceContainerLowest
        else -> MaterialTheme.hermes.line to MaterialTheme.colorScheme.surfaceContainerLowest
    }
    val time = BotHome.timeLabel(RoutineFeed.sec(timestamp), use24h = android.text.format.DateFormat.is24HourFormat(LocalContext.current))
    Surface(
        onClick = onToggle, shape = RoundedCornerShape(14.dp), color = fill, border = BorderStroke(1.dp, border),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Schedule, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(
                androidx.compose.ui.text.buildAnnotatedString {
                    withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.SemiBold)) { append(name) }
                    withStyle(androidx.compose.ui.text.SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant)) {
                        listOf(status, time).filter { it.isNotBlank() }.forEach { append(" · "); append(it) }
                    }
                },
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Icon(if (open) Icons.Default.ExpandMore else Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A staff -> bot message folded to one muted line ("Otto → Ezra · …"); tap toggles the ordinary bubble under it. */
@Composable
private fun StaffNoteRow(label: String, onToggle: () -> Unit) {
    Text(
        label,
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(8.dp)).clickable(onClick = onToggle).padding(horizontal = 6.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1, overflow = TextOverflow.Ellipsis
    )
}

/** Desktop's message toolbar, shown once under each finished agent answer. */
@Composable
private fun AssistantActions(
    text: String,
    canRetry: Boolean,
    readOnly: Boolean,
    voice: VoiceActions?,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onRetry: () -> Unit,
    onBranch: () -> Unit
) {
    Row(Modifier.padding(start = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        MessageAction(Icons.Default.ContentCopy, stringResource(R.string.a22_copy)) { onCopy(text) }
        MessageAction(Icons.Default.Share, stringResource(R.string.a22_share)) { onShare(text) }
        if (voice != null) {
            if (voice.speaking) MessageAction(Icons.Default.StopCircle, stringResource(R.string.a22_stop_reading), tint = MaterialTheme.colorScheme.primary) { voice.cancel() }
            else MessageAction(Icons.AutoMirrored.Filled.VolumeUp, stringResource(R.string.chat_read_aloud), enabled = !voice.busy && !voice.recording) {
                voice.speakText(text)
            }
        }
        if (canRetry && !readOnly) MessageAction(Icons.Default.Refresh, stringResource(R.string.a22_retry), onClick = onRetry)
        if (!readOnly) MessageAction(Icons.AutoMirrored.Filled.CallSplit, stringResource(R.string.a22_branch), onClick = onBranch)
    }
}

@Composable
private fun MessageAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .72f),
    onClick: () -> Unit
) {
    // 40dp visual, Material's minimum interactive size still applies to the touch target.
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(40.dp)) {
        Icon(icon, label, Modifier.size(16.dp), tint = if (enabled) tint else tint.copy(alpha = .3f))
    }
}

/** Chat header: back, live state, tappable title (session switcher), files and new chat. */
@Composable
private fun ChatThreadTopBar(
    chat: ActiveChat,
    artifactCount: Int,
    showBack: Boolean,
    onBack: () -> Unit,
    onSwitcher: () -> Unit,
    onArtifacts: () -> Unit,
    onNewChat: () -> Unit,
    newChatEnabled: Boolean = true,
    profiles: List<HermesProfile> = emptyList(),
    onProfile: (String) -> Unit = {}
) {
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 4.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showBack) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.a21_back)) }
            else Spacer(Modifier.width(10.dp))
            Row(
                Modifier.weight(1f).clip(MaterialTheme.shapes.medium).clickable(onClick = onSwitcher)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f, fill = false)) {
                    Text(
                        chat.title.ifBlank { stringResource(R.string.a21_untitled) },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    // The subtitle is its own target while the profile can change; the title still opens the switcher.
                    val pickProfile = profiles.size > 1
                    var profileMenu by remember { mutableStateOf(false) }
                    Box {
                    Row(
                        if (pickProfile) Modifier.clip(MaterialTheme.shapes.small).clickable(onClickLabel = stringResource(R.string.chat_change_profile)) { profileMenu = true }
                        else Modifier,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (chat.running) {
                            ThinkingIndicator(dotSize = 4.dp, spacing = 2.dp)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            if (chat.running) stringResource(R.string.a21_working)
                            else listOf(sessionSourceInfo(chat.source).label, chat.profile).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (chat.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (pickProfile) Icon(Icons.Default.UnfoldMore, null, Modifier.padding(start = 2.dp).size(14.dp),
                            tint = MaterialTheme.colorScheme.primary)
                    }
                    DropdownMenu(expanded = profileMenu, onDismissRequest = { profileMenu = false }) {
                        profiles.forEach { profile ->
                            DropdownMenuItem(
                                text = { Text(profile.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = { if (profile.name == chat.profile) Icon(Icons.Default.Check, null) },
                                onClick = { profileMenu = false; if (profile.name != chat.profile) onProfile(profile.name) }
                            )
                        }
                    }
                    }
                }
                Icon(Icons.Default.ExpandMore, stringResource(R.string.a21_switch_session), Modifier.padding(start = 2.dp).size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onArtifacts) {
                BadgedBox(badge = { if (artifactCount > 0) Badge { Text(artifactCount.coerceAtMost(99).toString()) } }) {
                    Icon(Icons.Default.FolderOpen, stringResource(R.string.a21_files))
                }
            }
            IconButton(onClick = onNewChat, enabled = newChatEnabled) { Icon(Icons.Outlined.AddComment, stringResource(R.string.ui_db18382a24)) }
        }
        HorizontalDivider(color = MaterialTheme.hermes.line)
    }
}

/**
 * Header of a bot's one continuous chat (Nova's mock): back, avatar with a live dot, name + role, the live status,
 * and a chevron. The whole middle is one target that opens the bot's details.
 */
@Composable
private fun BotChatTopBar(bot: BotChatHeader, running: Boolean, listening: Boolean = false, showBack: Boolean, onBack: () -> Unit) {
    val needsOk = bot.dot == com.nousresearch.hermesmobile.data.SessionDot.NEEDS_INPUT ||
        bot.approvals.any { it.state == com.nousresearch.hermesmobile.data.ApprovalCards.State.PENDING }
    val working = running || bot.dot == com.nousresearch.hermesmobile.data.SessionDot.WORKING
    val orange = com.nousresearch.hermesmobile.ui.theme.HermesTokens.Orange
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 4.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showBack) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.a21_back)) }
            else Spacer(Modifier.width(10.dp))
            Row(
                Modifier.weight(1f).clip(MaterialTheme.shapes.medium)
                    .clickable(onClickLabel = stringResource(R.string.botapp_details), onClick = bot.onDetails)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box {
                    com.nousresearch.hermesmobile.ui.components.ProfileAvatar(bot.profile, size = 48, avatarDataUrl = bot.avatar, modifier = Modifier.clip(CircleShape))
                    val dotColor = when {
                        needsOk -> orange
                        working -> MaterialTheme.colorScheme.primary
                        else -> null
                    }
                    if (dotColor != null) Box(
                        Modifier.align(Alignment.BottomEnd).size(13.dp).border(2.dp, MaterialTheme.colorScheme.background, CircleShape)
                            .padding(2.dp).background(dotColor, CircleShape)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    val role = com.nousresearch.hermesmobile.data.BotHome.roleTitle(bot.profile)
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(bot.profile.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (role.isNotBlank() && (needsOk || working || listening)) {
                            Spacer(Modifier.width(8.dp))
                            Text(role, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    when (com.nousresearch.hermesmobile.data.VoiceBubbles.header(listening, needsOk, working)) {
                        com.nousresearch.hermesmobile.data.VoiceBubbles.Header.LISTENING -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(7.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                            Spacer(Modifier.width(7.dp))
                            Text(stringResource(R.string.botapp_listening), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                        }
                        com.nousresearch.hermesmobile.data.VoiceBubbles.Header.NEEDS_OK -> Text(stringResource(R.string.botapp_needs_ok), style = MaterialTheme.typography.bodyMedium, color = orange, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        com.nousresearch.hermesmobile.data.VoiceBubbles.Header.WORKING -> Row(verticalAlignment = Alignment.CenterVertically) {
                            ThinkingIndicator(dotSize = 4.dp, spacing = 2.dp)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.a21_working), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                        }
                        com.nousresearch.hermesmobile.data.VoiceBubbles.Header.ROLE -> if (role.isNotBlank()) Text(role, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            bot.onCall?.let { call -> CallButton(bot.profile.label, call) }
        }
        HorizontalDivider(color = MaterialTheme.hermes.line)
    }
}

/** The bot header's call button: asks for the microphone first, then starts the live voice call. */
@Composable
private fun CallButton(botName: String, onCall: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val needed = stringResource(R.string.call_mic_needed)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onCall() else android.widget.Toast.makeText(context, needed, android.widget.Toast.LENGTH_SHORT).show()
    }
    IconButton(onClick = {
        val has = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (has) onCall() else permission.launch(android.Manifest.permission.RECORD_AUDIO)
    }) {
        Icon(Icons.Filled.Call, stringResource(R.string.call_button, botName))
    }
}

/** Floating pill above the composer, like Desktop's thread jump button. */
@Composable
private fun JumpToLatestButton(visible: Boolean, unseen: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn() + scaleIn(initialScale = .85f),
        exit = fadeOut() + scaleOut(targetScale = .85f)
    ) {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.hermes.lineStrong),
            shadowElevation = 3.dp
        ) {
            Row(
                Modifier.heightIn(min = 40.dp).padding(horizontal = if (unseen > 0) 14.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(Icons.Default.ArrowDownward, stringResource(R.string.a21_jump_latest), Modifier.size(18.dp))
                if (unseen > 0) Text(
                    pluralStringResource(R.plurals.a21_new_messages, unseen, unseen),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

/** Empty-thread intro with Desktop-style suggestion pills that prefill the composer. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatIntro(chat: ActiveChat, onSuggestion: (String) -> Unit) {
    val suggestions = listOf(
        Icons.Default.Checklist to stringResource(R.string.a21_suggest_plan),
        Icons.Default.Lightbulb to stringResource(R.string.a21_suggest_explain),
        Icons.Default.Summarize to stringResource(R.string.a21_suggest_summarize),
        Icons.Default.TravelExplore to stringResource(R.string.a21_suggest_research)
    )
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        HermesBrandMark(size = 48)
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.a21_intro_title), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(
            listOf(chat.profile, chat.model.substringAfterLast('/')).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            suggestions.forEach { (icon, suggestion) ->
                Surface(
                    onClick = { onSuggestion(suggestion) },
                    shape = RoundedCornerShape(50),
                    color = Color.Transparent,
                    border = BorderStroke(1.dp, MaterialTheme.hermes.lineStrong)
                ) {
                    Row(Modifier.heightIn(min = 40.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(suggestion, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.a22_intro_commands_hint), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun LiveStatusLane(statuses: List<LiveTaskStatus>) {
    if (statuses.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp)) {
        statuses.takeLast(3).forEach { status ->
            Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                if (status.status == "running" || status.status == "background") ThinkingIndicator(dotSize = 4.dp, spacing = 2.dp)
                else Icon(Icons.Default.CheckCircleOutline, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(7.dp))
                Text(status.label, style = MaterialTheme.typography.labelSmall)
                if (status.detail.isNotBlank()) {
                    Text(" · ${status.detail}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun artifactIcon(kind: String): ImageVector = when (kind) {
    "image" -> Icons.Default.Image
    "pdf" -> Icons.Default.PictureAsPdf
    else -> Icons.Default.Description
}

@Composable
private fun ArtifactLane(artifacts: List<ArtifactSuggestion>, onOpen: (String) -> Unit) {
    if (artifacts.isEmpty()) return
    LazyRow(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        contentPadding = PaddingValues(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        item {
            Text(stringResource(R.string.a22_artifacts), Modifier.padding(horizontal = 4.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(artifacts.takeLast(8), key = { it.path }) { artifact ->
            AssistChip(
                onClick = { onOpen(artifact.path) },
                label = { Text(artifact.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp)) },
                leadingIcon = { Icon(artifactIcon(artifact.kind), null, Modifier.size(16.dp)) }
            )
        }
    }
}

@Composable
private fun QueueLane(
    queuedPrompts: List<QueuedPrompt>,
    onEdit: (QueuedPrompt) -> Unit,
    onRemove: (String) -> Unit,
    onMove: (String, Int) -> Unit,
    onClear: () -> Unit,
    onRetry: (String) -> Unit = {}
) {
    if (queuedPrompts.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Schedule, null, Modifier.padding(start = 4.dp).size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.a22_queued, queuedPrompts.size), style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f).padding(start = 6.dp))
            TextButton(onClick = onClear) { Text(stringResource(R.string.ui_83b12c2216)) }
        }
        queuedPrompts.take(4).forEachIndexed { index, item ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.hermes.line),
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
            ) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            item.text.ifBlank { item.attachments.joinToString { it.name } },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall
                        )
                        // From the outbox: never re-sent by itself when held, and what is queued after it waits
                        // (Tzvi 2026-11-15, Shomer t_478c28f5).
                        val heldLabel = when (item.hold) {
                            QueuedPrompt.HOLD_UNCONFIRMED -> R.string.queue_item_unconfirmed
                            QueuedPrompt.HOLD_NOT_SENT -> R.string.queue_item_not_sent
                            QueuedPrompt.HOLD_EDIT -> R.string.queue_item_edit_not_applied
                            QueuedPrompt.HOLD_SENDING -> R.string.queue_item_sending
                            else -> null
                        }
                        if (heldLabel != null) Text(
                            stringResource(heldLabel),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (item.hold == QueuedPrompt.HOLD_SENDING) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.error
                        )
                    }
                    // Going out now: nothing to do until the gateway answers.
                    if (item.hold == QueuedPrompt.HOLD_SENDING) return@Row
                    if (com.nousresearch.hermesmobile.data.OwnerRefusal.waitsForYou(item)) {
                        TextButton(onClick = { onRetry(item.id) }) { Text(stringResource(R.string.queue_item_send_again)) }
                    }
                    IconButton(onClick = { onMove(item.id, -1) }, enabled = index > 0) {
                        Icon(Icons.Default.KeyboardArrowUp, stringResource(R.string.a22_move_up), Modifier.size(18.dp))
                    }
                    IconButton(onClick = { onMove(item.id, 1) }, enabled = index < queuedPrompts.lastIndex) {
                        Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.a22_move_down), Modifier.size(18.dp))
                    }
                    IconButton(onClick = { onEdit(item) }) { Icon(Icons.Default.Edit, stringResource(R.string.ui_464c4ffd01), Modifier.size(16.dp)) }
                    IconButton(onClick = { onRemove(item.id) }) { Icon(Icons.Default.Close, stringResource(R.string.ui_c3812fc4ac), Modifier.size(16.dp)) }
                }
            }
        }
        if (queuedPrompts.size > 4) {
            Text(stringResource(R.string.a22_more_queued, queuedPrompts.size - 4), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
        }
    }
}

/**
 * The line over the composer while messages wait for a turn the gateway is running (t_cde1eeab): "Queued, sends when
 * Ezra's turn ends", or, when that turn waits for an approval in this chat, "Ezra is waiting for your OK above" with
 * Show, which brings the card (at the newest point of the chat) into view.
 */
@Composable
private fun TurnWaitBanner(banner: com.nousresearch.hermesmobile.data.OwnerRefusal.Banner?, onShow: () -> Unit) {
    banner ?: return
    val waiting = banner is com.nousresearch.hermesmobile.data.OwnerRefusal.Banner.WaitingForOk
    Surface(
        color = if (waiting) com.nousresearch.hermesmobile.ui.theme.HermesTokens.Orange.copy(alpha = .14f) else MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Schedule, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                when (banner) {
                    is com.nousresearch.hermesmobile.data.OwnerRefusal.Banner.WaitingForOk -> stringResource(R.string.queue_waiting_for_ok, banner.bot)
                    is com.nousresearch.hermesmobile.data.OwnerRefusal.Banner.QueuedForTurn ->
                        banner.bot?.let { stringResource(R.string.queue_held_for_turn, it) } ?: stringResource(R.string.queue_held_for_turn_generic)
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f).padding(start = 8.dp)
            )
            if (waiting) TextButton(onClick = onShow) { Text(stringResource(R.string.queue_waiting_for_ok_show)) }
        }
    }
}

/** Date separator — centered timestamp between dashed hairlines, like the reference UI. */
@Composable
internal fun DaySeparatorRow(label: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        DashedDivider(Modifier.weight(1f))
        Text(label, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        DashedDivider(Modifier.weight(1f))
    }
}

internal data class ChatDisplayRow(val key: String, val dayMillis: Long? = null, val entry: ChatTimelineItem? = null)

private fun chatDisplayRows(timeline: List<ChatTimelineItem>): List<ChatDisplayRow> = buildList {
    var lastDay = Long.MIN_VALUE
    timeline.forEach { entry ->
        val ts = (entry as? ChatTimelineItem.Message)?.message?.timestamp ?: 0L
        if (ts > 0L) {
            val millis = if (ts < 10_000_000_000L) ts * 1000L else ts
            val day = java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()
            if (day != lastDay) {
                add(ChatDisplayRow(key = "day:$day:$millis", dayMillis = millis))
                lastDay = day
            }
        }
        add(ChatDisplayRow(key = entry.key, entry = entry))
    }
}

@Composable
internal fun dayLabel(millis: Long): String {
    val context = LocalContext.current
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val zoned = java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault())
    val time = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(millis))
    val today = java.time.LocalDate.now()
    return when (zoned.toLocalDate()) {
        today -> stringResource(R.string.a22_today_at, time)
        today.minusDays(1) -> stringResource(R.string.a22_yesterday_at, time)
        else -> {
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale,
                if (zoned.year == today.year) "EEEMMMd" else "yMMMd")
            java.text.SimpleDateFormat(pattern, locale).format(java.util.Date(millis)) + " · " + time
        }
    }
}

/** Reference-style "Switch session" sheet: search, recents, current-session check. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwitchSessionSheet(
    chat: ActiveChat,
    sessions: List<HermesSession>,
    onDismiss: () -> Unit,
    onOpen: (HermesSession) -> Unit,
    onNewChat: () -> Unit,
    onAllSessions: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text(stringResource(R.string.a21_switch_session), style = MaterialTheme.typography.titleLarge)
            SheetSearchField(query, { query = it }, stringResource(R.string.ui_8abdf3b226))
            val visible = remember(sessions, query) {
                sessions.filter { !it.hidden && !it.archived }
                    .filter { query.isBlank() || it.title.contains(query, true) || it.profile.contains(query, true) }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 380.dp)) {
                items(visible, key = { it.profile + ":" + it.id }) { session ->
                    val current = session.id == chat.storedSessionId && session.profile == chat.profile
                    Surface(color = if (current) MaterialTheme.hermes.accentTint else Color.Transparent, shape = RoundedCornerShape(12.dp)) {
                        FlatRow(
                            onClick = { onOpen(session) },
                            leading = { SessionSourceAvatar(session.source, size = 32) },
                            trailing = {
                                if (current) Icon(Icons.Default.Check, stringResource(R.string.a22_current_session), Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary)
                                else Text(relativeDate(session.lastActive), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        ) {
                            Text(session.displayTitle.ifBlank { stringResource(R.string.a21_untitled) }, style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(sessionMeta(session), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onNewChat, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Icon(Icons.Default.Add, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.a14_new_chat))
                }
                OutlinedButton(onClick = onAllSessions, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.a14_all_chats))
                    Spacer(Modifier.width(6.dp))
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun SheetSearchField(value: String, onChange: (String) -> Unit, placeholder: String) =
    HermesSearchField(value, onChange, placeholder, Modifier.padding(vertical = 8.dp))

/** Reference-style Artifacts sheet: kind tabs, search and quick-open rows. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArtifactsSheet(artifacts: List<ArtifactSuggestion>, onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    var tab by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text(stringResource(R.string.a22_artifacts), style = MaterialTheme.typography.titleLarge)
            SheetSearchField(query, { query = it }, stringResource(R.string.a22_search_artifacts))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val images = artifacts.count { it.kind == "image" }
                FilterChip(tab == "all", { tab = "all" }, label = { Text(stringResource(R.string.a22_all_count, artifacts.size)) })
                FilterChip(tab == "image", { tab = "image" }, label = { Text(stringResource(R.string.a22_images_count, images)) })
                FilterChip(tab == "file", { tab = "file" }, label = { Text(stringResource(R.string.a22_files_count, artifacts.size - images)) })
            }
            val filtered = artifacts
                .filter { tab == "all" || (tab == "image") == (it.kind == "image") }
                .filter { query.isBlank() || it.name.contains(query, true) || it.path.contains(query, true) }
            if (filtered.isEmpty()) {
                Text(
                    stringResource(R.string.a22_no_artifacts),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    textAlign = TextAlign.Center
                )
            } else {
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 400.dp)) {
                    items(filtered, key = { it.path }) { artifact ->
                        FlatRow(
                            onClick = { onOpen(artifact.path) },
                            leading = {
                                Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.hermes.accentTint),
                                    contentAlignment = Alignment.Center) {
                                    Icon(artifactIcon(artifact.kind), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                                }
                            },
                            trailing = { Icon(Icons.Default.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                        ) {
                            Text(artifact.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(artifact.path.substringBeforeLast('/').substringAfterLast('/'), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Text(
                pluralStringResource(R.plurals.a22_items, filtered.size, filtered.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                textAlign = TextAlign.Center
            )
        }
    }
}

/** Output of a display-only slash command (`/status`, `/usage`, `/help`…). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CommandOutputSheet(output: CommandOutput, onCopy: (String) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Code, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text(output.command, style = MaterialTheme.typography.titleMedium.copy(fontFamily = HermesMono),
                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = { onCopy(output.output) }) { Icon(Icons.Default.ContentCopy, stringResource(R.string.a22_copy)) }
            }
            Surface(
                color = MaterialTheme.hermes.codeBlock,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.hermes.codeBlockBorder),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            ) {
                SelectionContainer {
                    Text(
                        output.output.take(48_000),
                        Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(14.dp),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = HermesMono)
                    )
                }
            }
        }
    }
}
