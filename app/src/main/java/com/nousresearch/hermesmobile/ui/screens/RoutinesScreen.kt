@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nousresearch.hermesmobile.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.dp
import com.nousresearch.hermesmobile.R
import com.nousresearch.hermesmobile.data.BotHome
import com.nousresearch.hermesmobile.data.RoutedBot
import com.nousresearch.hermesmobile.data.RoutineFeed
import com.nousresearch.hermesmobile.data.RoutineFeed.Card
import com.nousresearch.hermesmobile.data.RoutineFeed.State
import com.nousresearch.hermesmobile.ui.components.MarkdownLite
import com.nousresearch.hermesmobile.ui.components.ProfileAvatar
import com.nousresearch.hermesmobile.ui.theme.HermesTokens
import com.nousresearch.hermesmobile.ui.theme.hermes
import kotlinx.coroutines.launch

/** The two tabs at the top of the start page (Tzvi 2026-11-18, option A). */
enum class HomeTab { BOTS, ROUTINES }

private val RoutineOrange = HermesTokens.Orange
@Composable private fun routineRed() = if (MaterialTheme.hermes.isDark) HermesTokens.Danger else HermesTokens.DangerLight
@Composable private fun routineGreen() = if (MaterialTheme.hermes.isDark) HermesTokens.Success else HermesTokens.SuccessLight

/**
 * "Bots  Routines" as the page title: the current one dark, the other grey. A red dot on Routines when a card failed and
 * is unseen, orange when one needs you.
 */
@Composable
internal fun HomeTabs(selected: HomeTab, dot: RoutineFeed.Dot, modifier: Modifier = Modifier, onSelect: (HomeTab) -> Unit) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        HomeTab.entries.forEach { tab ->
            val on = tab == selected
            Box(
                Modifier.clip(RoundedCornerShape(8.dp))
                    .semantics { this.selected = on; role = Role.Tab }
                    .clickable(enabled = !on) { onSelect(tab) }
                    .padding(end = 14.dp, top = 2.dp, bottom = 2.dp)
            ) {
                Text(
                    stringResource(if (tab == HomeTab.BOTS) R.string.botapp_title else R.string.routines_tab),
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 1,
                    color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .55f)
                )
                if (tab == HomeTab.ROUTINES && dot != RoutineFeed.Dot.NONE) Box(
                    Modifier.align(Alignment.TopEnd).offset(x = 8.dp, y = 2.dp).size(9.dp).clip(CircleShape)
                        .background(if (dot == RoutineFeed.Dot.FAILED) routineRed() else RoutineOrange)
                )
            }
        }
    }
}

/** The Routines tab's data and view-model calls, handed to [BotsScreen]. */
class RoutinesHome(
    val feed: RoutineFeed.Feed,
    val loading: Boolean,
    val onRefresh: (Boolean) -> Unit,
    val onSeen: (Collection<String>) -> Unit,
    val onDismiss: (Card) -> Unit,
    /** Dismiss (true) or Undo/Restore (false): on this phone only. */
    val onHide: (Card, Boolean) -> Unit,
    val onAnswer: (Card, Map<Int, String>) -> Unit,
    val onAskFix: (Card) -> Unit,
    val onOpenBot: (Card) -> Unit,
    /** Each bot's newest real message (routeKey -> text), for the home row when the newest row is a silence token. */
    val lastLines: Map<String, String> = emptyMap()
)

/** What the Routines tab can do. Every send is a tap on a button that says what it sends. */
internal class RoutineUiActions(
    val onBots: () -> Unit,
    val onMenu: () -> Unit,
    val onRefresh: () -> Unit,
    val onSeen: (Collection<String>) -> Unit,
    val onDismiss: (Card) -> Unit,
    val onHide: (Card, Boolean) -> Unit,
    val onAnswer: (Card, Map<Int, String>) -> Unit,
    val onAskFix: (Card) -> Unit,
    val onOpenBot: (Card) -> Unit,
    val onEnsureAvatar: (com.nousresearch.hermesmobile.data.HermesProfile) -> Unit
)

/** Nova's R2/R3: summary, filter chips, Needs attention, then by time, then the quiet group. */
@Composable
internal fun RoutinesContent(
    feed: RoutineFeed.Feed,
    bots: List<RoutedBot>,
    avatarAssets: Map<String, String>,
    loading: Boolean,
    actions: RoutineUiActions
) {
    val use24h = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val botsByKey = remember(bots) { bots.associateBy { it.routeKey } }
    val chief = remember(bots) { BotHome.chief(bots) }
    var botFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var stateFilter by rememberSaveable { mutableStateOf<State?>(null) }
    val shown = remember(feed, botFilter, stateFilter) { RoutineFeed.filter(feed, botFilter, stateFilter) }
    var sheet by remember { mutableStateOf<String?>(null) }
    val sheetCard = sheet?.let { k -> feed.all.firstOrNull { it.key == k } }
    // On screen: the cards needing attention count as seen (the tab's dot goes).
    val attentionKeys = remember(feed) { feed.attention.map { it.key } }
    LaunchedEffect(attentionKeys) { actions.onSeen(attentionKeys) }
    androidx.activity.compose.BackHandler(onBack = actions.onBots)
    // Dismiss (swipe or the sheet's button): gone from the feed at once, Undo for a few seconds. Phone-only.
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showHidden by rememberSaveable { mutableStateOf(false) }
    val dismissedLabel = stringResource(R.string.routines_dismissed_snack)
    val undoLabel = stringResource(R.string.routines_undo)
    val hide: (Card) -> Unit = { card ->
        actions.onHide(card, true)
        if (sheet == card.key) sheet = null
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val r = snackbar.showSnackbar(dismissedLabel.format(card.name), actionLabel = undoLabel, withDismissAction = false, duration = SnackbarDuration.Short)
            if (r == SnackbarResult.ActionPerformed) actions.onHide(card, false)
        }
    }

    val cardOf: @Composable (Card) -> Unit = { card ->
        val bot = botsByKey[card.routeKey]
        if (bot != null) LaunchedEffect(bot.profile.name, bot.profile.hasAvatar) { actions.onEnsureAvatar(bot.profile) }
        SwipeAway(card, onHide = hide) {
            RoutineCardView(card, bot, bot?.let { avatarAssets[it.profile.name] }, use24h, chief?.label, onOpen = { sheet = card.key }, actions = actions)
        }
    }

    Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 48.dp)) {
        item(key = "header") {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HomeTabs(HomeTab.ROUTINES, RoutineFeed.Dot.NONE, Modifier.weight(1f)) { if (it == HomeTab.BOTS) actions.onBots() }
                    if (loading) CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
                    else IconButton(onClick = actions.onRefresh) { Icon(Icons.Default.Refresh, stringResource(R.string.routines_refresh)) }
                    Surface(onClick = actions.onMenu, shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.size(44.dp)) {
                        Box(contentAlignment = Alignment.Center) { Icon(Icons.Default.Person, stringResource(R.string.botapp_menu), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
                val dim = MaterialTheme.colorScheme.onSurfaceVariant
                val red = routineRed()
                Text(buildAnnotatedString {
                    withStyle(SpanStyle(color = dim)) { append(stringResource(R.string.routines_today)); append(" · ") }
                    if (feed.needYou > 0) {
                        withStyle(SpanStyle(color = RoutineOrange, fontWeight = FontWeight.SemiBold)) { append(pluralStringResource(R.plurals.botapp_summary_need, feed.needYou, feed.needYou)) }
                        withStyle(SpanStyle(color = dim)) { append(" · ") }
                    }
                    if (feed.failed > 0) {
                        withStyle(SpanStyle(color = red, fontWeight = FontWeight.SemiBold)) { append(pluralStringResource(R.plurals.routines_summary_failed, feed.failed, feed.failed)) }
                        withStyle(SpanStyle(color = dim)) { append(" · ") }
                    }
                    withStyle(SpanStyle(color = dim)) { append(pluralStringResource(R.plurals.routines_summary_ran, feed.ran, feed.ran)) }
                }, style = MaterialTheme.typography.bodyLarge)
            }
        }
        item(key = "filters") {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterPill(stringResource(R.string.routines_filter_all), null, botFilter == null && stateFilter == null) { botFilter = null; stateFilter = null }
                FilterPill(stringResource(R.string.routines_filter_needs), feed.needYou.takeIf { it > 0 }, stateFilter == State.NEEDS_YOU, RoutineOrange) {
                    stateFilter = if (stateFilter == State.NEEDS_YOU) null else State.NEEDS_YOU
                }
                FilterPill(stringResource(R.string.routines_filter_failed), feed.failed.takeIf { it > 0 }, stateFilter == State.FAILED, routineRed()) {
                    stateFilter = if (stateFilter == State.FAILED) null else State.FAILED
                }
                feed.all.map { it.routeKey }.distinct().mapNotNull { botsByKey[it] }.sortedBy { it.label.lowercase() }.forEach { bot ->
                    FilterPill(bot.label, null, botFilter == bot.routeKey, avatar = { ProfileAvatar(bot.profile, size = 22, avatarDataUrl = avatarAssets[bot.profile.name]) }) {
                        botFilter = if (botFilter == bot.routeKey) null else bot.routeKey
                    }
                }
            }
        }
        if (loading && feed.empty) item(key = "loading") { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) }
        if (!loading && shown.empty && shown.hidden.isEmpty()) item(key = "empty") {
            Text(stringResource(R.string.routines_empty), Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        listOf(
            R.string.routines_section_attention to shown.attention,
            R.string.routines_section_today to shown.today,
            R.string.routines_section_overnight to shown.overnight,
            R.string.routines_section_yesterday to shown.yesterday
        ).forEach { (label, cards) ->
            if (cards.isEmpty()) return@forEach
            item(key = "h:$label") { RoutineSectionLabel(stringResource(label)) }
            items(cards, key = { "c:" + it.key }) { cardOf(it) }
        }
        if (shown.quiet.isNotEmpty()) item(key = "quiet") {
            QuietGroup(shown.quiet, botsByKey, use24h, onOpen = { sheet = it.key })
        }
        if (shown.hidden.isNotEmpty()) {
            item(key = "hidden-toggle") {
                TextButton(onClick = { showHidden = !showHidden }, Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Icon(if (showHidden) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    Text(if (showHidden) stringResource(R.string.routines_hide_dismissed) else stringResource(R.string.routines_show_dismissed, shown.hidden.size),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (showHidden) items(shown.hidden, key = { "x:" + it.key }) { card ->
                DismissedRow(card, botsByKey[card.routeKey], use24h, onOpen = { sheet = card.key }, onRestore = { actions.onHide(card, false) })
            }
        }
    }
    SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp))
    }

    sheetCard?.let { card ->
        val bot = botsByKey[card.routeKey]
        RoutineSheet(card, bot, bot?.let { avatarAssets[it.profile.name] }, use24h, chief?.label, onDismiss = { sheet = null }, actions = actions,
            onHide = { if (card.hidden) { actions.onHide(card, false); sheet = null } else hide(card) })
    }
}

/**
 * A card swipes away either way (Tzvi 2026-11-18). The feed drops it at once; Undo brings it back as a fresh row, so
 * the box state is not reused. TalkBack gets the same as a custom action.
 */
@Composable
private fun SwipeAway(card: Card, onHide: (Card) -> Unit, content: @Composable () -> Unit) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val state = rememberSwipeToDismissBoxState()
    val label = stringResource(R.string.routines_dismiss)
    SwipeToDismissBox(
        state = state,
        modifier = Modifier.semantics { customActions = listOf(CustomAccessibilityAction(label) { onHide(card); true }) },
        onDismiss = { value ->
            if (value != SwipeToDismissBoxValue.Settled) {
                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
                onHide(card)
            } else scope.launch { state.reset() }
        },
        backgroundContent = {
            val active = state.dismissDirection != SwipeToDismissBoxValue.Settled
            val start = state.dismissDirection == SwipeToDismissBoxValue.StartToEnd
            Row(
                Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp).clip(RoundedCornerShape(18.dp))
                    .background(if (active) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent).padding(horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (start) Arrangement.Start else Arrangement.End
            ) {
                if (active) {
                    Icon(Icons.Default.Close, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    ) { content() }
}

/** One dismissed card under "Show dismissed": name · bot · time, tap to read, Restore to put it back. */
@Composable
private fun DismissedRow(card: Card, bot: RoutedBot?, use24h: Boolean, onOpen: () -> Unit, onRestore: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(card.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(cardMeta(card, bot, use24h), style = MaterialTheme.typography.bodySmall, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .7f))
        }
        TextButton(onClick = onRestore) { Text(stringResource(R.string.routines_restore)) }
    }
}

@Composable
private fun RoutineSectionLabel(name: String) {
    Text(
        name.uppercase(), Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 6.dp),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        letterSpacing = TextUnit(1.2f, TextUnitType.Sp)
    )
}

@Composable
private fun FilterPill(label: String, count: Int?, on: Boolean, countColor: Color = Color.Unspecified, avatar: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Surface(
        onClick = onClick, shape = RoundedCornerShape(50),
        color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceContainerLowest,
        border = if (on) null else BorderStroke(1.dp, MaterialTheme.hermes.line)
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (avatar != null) { avatar(); Spacer(Modifier.width(6.dp)) }
            Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface)
            if (count != null) {
                Spacer(Modifier.width(6.dp))
                Text(count.toString(), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                    color = if (on) MaterialTheme.colorScheme.surface else countColor)
            }
        }
    }
}

private fun cardTime(card: Card, use24h: Boolean): String {
    val last = BotHome.timeLabel(card.atSec, use24h = use24h)
    if (card.count <= 1 || card.firstAtSec == card.atSec) return last
    val first = BotHome.timeLabel(card.firstAtSec, use24h = use24h)
    return if (first == last) last else "$first–$last"
}

/** "Ezra · 7:45" under the routine's name. */
private fun cardMeta(card: Card, bot: RoutedBot?, use24h: Boolean) = "${bot?.label ?: card.profile} · ${cardTime(card, use24h)}"

@Composable
private fun StatusChip(card: Card) {
    when {
        card.state == State.FAILED -> Surface(shape = RoundedCornerShape(8.dp), color = routineRed()) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("!", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(6.dp))
                Text(if (card.count > 1) stringResource(R.string.routines_state_failed_n, card.count) else stringResource(R.string.routines_state_failed),
                    color = Color.White, style = MaterialTheme.typography.labelLarge)
            }
        }
        card.state == State.NEEDS_YOU -> Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.hermes.orangeTint) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Shield, null, Modifier.size(15.dp), tint = RoutineOrange)
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.routines_state_needs), color = RoutineOrange, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
        }
        card.state == State.FIXED && !card.dismissed -> Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text(if (card.count > 1) stringResource(R.string.routines_state_failed_n, card.count) else stringResource(R.string.routines_state_failed),
                Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> Icon(Icons.Default.Check, null, Modifier.size(18.dp), tint = routineGreen())
    }
}

@Composable
private fun CardHeader(card: Card, bot: RoutedBot?, avatar: String?, use24h: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (bot != null) ProfileAvatar(bot.profile, size = 36, avatarDataUrl = avatar)
        else Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Schedule, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(card.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(cardMeta(card, bot, use24h), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        StatusChip(card)
    }
}

/** Nova's R8: one card per routine result, its look by state. Tapping it opens the full text. */
@Composable
private fun RoutineCardView(card: Card, bot: RoutedBot?, avatar: String?, use24h: Boolean, chiefLabel: String?, onOpen: () -> Unit, actions: RoutineUiActions) {
    val red = routineRed()
    val fixed = card.state == State.FIXED && !card.dismissed
    val shape = RoundedCornerShape(18.dp)
    val border = when (card.state) {
        State.FAILED -> BorderStroke(1.dp, red.copy(alpha = .45f))
        State.NEEDS_YOU -> BorderStroke(1.dp, RoutineOrange.copy(alpha = .45f))
        else -> BorderStroke(1.dp, MaterialTheme.hermes.line)
    }
    val base = MaterialTheme.colorScheme.surfaceContainerLowest
    Surface(
        onClick = onOpen, shape = shape, color = base, border = border,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
    ) {
        Box(if (card.state == State.FAILED) Modifier.background(Brush.verticalGradient(listOf(MaterialTheme.hermes.redTint, base))) else Modifier) {
            if (fixed) Box(Modifier.matchParentSize()) { Box(Modifier.fillMaxHeight().width(4.dp).background(red)) }
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp)) {
                CardHeader(card, bot, avatar, use24h)
                Spacer(Modifier.height(10.dp))
                val ynab = card.questions.isNotEmpty() && card.answerable && card.state == State.NEEDS_YOU
                if (ynab) {
                    val open = card.unanswered
                    val list = open.take(3).joinToString(" · ") { "${it.payee} ${it.amount}" } +
                        if (open.size > 3) " · " + stringResource(R.string.routines_more, open.size - 3) else ""
                    Text(buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(pluralStringResource(R.plurals.routines_need_category, open.size, open.size)) }
                        append(" "); append(list)
                    }, style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onOpen, modifier = Modifier.fillMaxWidth(), colors = darkButton()) {
                        Text(pluralStringResource(R.plurals.routines_pick, open.size, open.size))
                    }
                    return@Column
                }
                val preview = RoutineFeed.preview(card.text)
                Text(preview, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                val longer = RoutineFeed.preview(card.text, 4).lines().size > 3
                if (fixed) {
                    Spacer(Modifier.height(10.dp))
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.hermes.greenTint, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = routineGreen())
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (card.backSinceSec > 0) stringResource(R.string.routines_back_since, BotHome.timeLabel(card.backSinceSec, use24h = use24h))
                                else stringResource(R.string.routines_ran_fine, BotHome.timeLabel(card.lastGoodSec, use24h = use24h)),
                                color = routineGreen(), style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
                when {
                    card.state == State.FAILED -> Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (chiefLabel != null) Button(onClick = { actions.onAskFix(card) }, colors = darkButton()) { Text(stringResource(R.string.routines_ask_fix, chiefLabel)) }
                        OutlinedButton(onClick = onOpen) { Text(stringResource(R.string.routines_see_details)) }
                    }
                    fixed -> Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { actions.onDismiss(card) }) { Text(stringResource(R.string.routines_got_it)) }
                        OutlinedButton(onClick = onOpen) { Text(stringResource(R.string.routines_see_details)) }
                    }
                    else -> {
                        if (longer) ShowAll(onOpen)
                        if (card.state == State.NEEDS_YOU && bot != null) OutlinedButton(onClick = { actions.onOpenBot(card) }, Modifier.padding(top = 6.dp)) {
                            Icon(Icons.AutoMirrored.Filled.Reply, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.routines_reply_to, bot.label))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun darkButton() = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.onSurface, contentColor = MaterialTheme.colorScheme.surface)

@Composable
private fun ShowAll(onClick: () -> Unit) {
    Row(Modifier.padding(top = 8.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.routines_show_all), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(Icons.Default.ExpandMore, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** "Ran quietly · nothing new": one dashed line; open, one line per routine; a routine with results opens them. */
@Composable
private fun QuietGroup(quiet: List<RoutineFeed.Quiet>, botsByKey: Map<String, RoutedBot>, use24h: Boolean, onOpen: (Card) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
        RoutineSectionLabel(stringResource(R.string.routines_section_quiet))
        Surface(
            onClick = { open = !open }, shape = RoundedCornerShape(16.dp), color = Color.Transparent,
            border = BorderStroke(1.dp, MaterialTheme.hermes.lineStrong.copy(alpha = .5f)), modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Schedule, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.routines_quiet_title), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    Text(pluralStringResource(R.plurals.routines_quiet_count, quiet.size, quiet.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (open) quiet.forEach { q ->
                    var lineOpen by rememberSaveable(q.routeKey + q.name) { mutableStateOf(false) }
                    HorizontalDivider(color = MaterialTheme.hermes.line)
                    val bot = botsByKey[q.routeKey]
                    val detail = if (q.cards.isEmpty()) stringResource(R.string.routines_quiet_ran, BotHome.timeLabel(q.lastSec, use24h = use24h))
                        else pluralStringResource(R.plurals.routines_quiet_runs, q.runs, q.runs)
                    Row(
                        Modifier.fillMaxWidth().then(if (q.cards.isNotEmpty()) Modifier.clickable { lineOpen = !lineOpen } else Modifier)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(buildAnnotatedString {
                            withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append(q.name) }
                            withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant)) { append(" · ${bot?.label ?: q.profile} · $detail") }
                        }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        if (q.cards.isNotEmpty()) Icon(if (lineOpen) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (lineOpen) q.cards.forEach { c ->
                        Text(
                            "${BotHome.timeLabel(c.atSec, use24h = use24h)} · ${RoutineFeed.preview(c.text, 2)}",
                            Modifier.fillMaxWidth().clickable { onOpen(c) }.padding(start = 28.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * The full result (R5), or, for the budget routine's newest list, the answer sheet (R4): one row per transaction with
 * its suggested categories as chips, Skip and Other…; "Send N answers" sends only the rows tapped, as one message.
 */
@Composable
private fun RoutineSheet(card: Card, bot: RoutedBot?, avatar: String?, use24h: Boolean, chiefLabel: String?, onDismiss: () -> Unit, actions: RoutineUiActions, onHide: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val picks = remember(card.key) { mutableStateMapOf<Int, String>() }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f)) {
            Box(Modifier.padding(horizontal = 20.dp)) { CardHeader(card, bot, avatar, use24h) }
            HorizontalDivider(Modifier.padding(top = 12.dp), color = MaterialTheme.hermes.line)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp)) {
                if (card.questions.isNotEmpty()) {
                    if (!card.answerable) Text(stringResource(R.string.routines_older_list), Modifier.padding(bottom = 8.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    card.questions.forEach { q -> QuestionRow(q, card.answered[q.n], picks[q.n], enabled = card.answerable, onPick = { v -> if (v == null) picks.remove(q.n) else picks[q.n] = v }) }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = MaterialTheme.hermes.line)
                    Spacer(Modifier.height(12.dp))
                }
                MarkdownLite(card.text)
            }
            HorizontalDivider(color = MaterialTheme.hermes.line)
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (bot != null) OutlinedButton(onClick = { onDismiss(); actions.onOpenBot(card) }, Modifier.weight(1f)) {
                        Text(if (card.questions.isNotEmpty()) stringResource(R.string.routines_open_chat) else stringResource(R.string.routines_reply_to, bot.label), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    when {
                        card.questions.isNotEmpty() && card.answerable -> {
                            val n = picks.count { (k, v) -> v.isNotBlank() && card.answered[k] == null }
                            Button(
                                onClick = { val chosen = picks.toMap(); onDismiss(); actions.onAnswer(card, chosen) },
                                enabled = n > 0 && bot != null, modifier = Modifier.weight(1f), colors = darkButton()
                            ) { Text(pluralStringResource(R.plurals.routines_send, n, n)) }
                        }
                        card.state == State.FAILED && chiefLabel != null ->
                            Button(onClick = { onDismiss(); actions.onAskFix(card) }, Modifier.weight(1f), colors = darkButton()) {
                                Text(stringResource(R.string.routines_ask_fix, chiefLabel), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        else -> TextButton(onClick = onDismiss) { Text(stringResource(R.string.routines_close)) }
                    }
                }
                if (card.questions.isNotEmpty() && card.answerable && bot != null) Text(
                    stringResource(R.string.routines_send_hint, bot.label), Modifier.fillMaxWidth().padding(top = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                // Dismiss for people who don't swipe (Tzvi 2026-11-18); on a dismissed card, Restore. Phone-only.
                TextButton(onClick = onHide, Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp)) {
                    Icon(if (card.hidden) Icons.Default.Restore else Icons.Default.Close, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (card.hidden) R.string.routines_restore else R.string.routines_dismiss), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun QuestionRow(q: RoutineFeed.Question, sent: String?, picked: String?, enabled: Boolean, onPick: (String?) -> Unit) {
    var other by remember(q.n) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${q.n}. ${q.payee} · ${q.amount}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(q.date, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(6.dp))
        val green = routineGreen()
        when {
            sent != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = green)
                Spacer(Modifier.width(6.dp))
                Text("${display(sent)} · ${stringResource(R.string.routines_sent)}", color = green, style = MaterialTheme.typography.bodyLarge)
            }
            picked != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = green)
                Spacer(Modifier.width(6.dp))
                Text(display(picked), Modifier.weight(1f), color = green, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                TextButton(onClick = { onPick(null) }) { Text(stringResource(R.string.routines_change), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            other != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(other.orEmpty(), { other = it }, Modifier.weight(1f), singleLine = true,
                    placeholder = { Text(stringResource(R.string.routines_other_hint)) })
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { val v = other.orEmpty().trim(); if (v.isNotEmpty()) { onPick(v); other = null } }) { Text("OK") }
            }
            else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                q.options.forEach { opt -> AnswerChip(opt, enabled) { onPick(opt) } }
                AnswerChip(stringResource(R.string.routines_skip), enabled, dashed = true) { onPick(RoutineFeed.SKIP) }
                AnswerChip(stringResource(R.string.routines_other), enabled) { other = "" }
            }
        }
        HorizontalDivider(Modifier.padding(top = 10.dp), color = MaterialTheme.hermes.line)
    }
}

@Composable
private fun display(answer: String) = if (answer == RoutineFeed.SKIP) stringResource(R.string.routines_skip) else answer

@Composable
private fun AnswerChip(label: String, enabled: Boolean, dashed: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick, enabled = enabled, shape = RoundedCornerShape(50),
        color = if (dashed) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, if (dashed) MaterialTheme.hermes.lineStrong.copy(alpha = .5f) else MaterialTheme.hermes.line)
    ) {
        Text(label, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
            color = if (!enabled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .5f) else if (dashed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
    }
}
