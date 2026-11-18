package com.nousresearch.hermesmobile.data

import java.util.Calendar

/**
 * The Routines tab (Tzvi 2026-11-18, Nova's option A): what the scheduled jobs said, as cards, across every bot.
 *
 * Where a routine result comes from (no look-alike detection):
 *  - The delivered result in a bot's chat: the hermes-android plugin stores it between a head and an end label that
 *    share a fresh random id, every line quoted ([RoutinePosts.parts]). The gateway has no structured field on that row
 *    (Hermes merges back-to-back bot turns and drops side fields), so the label is the marker; its id is the card id.
 *  - The agent-wake copy (`[Cronjob "<name>" output — scheduled job, not the user. …]`): a user row the gateway marks
 *    `display_kind = internal_notification`. Only that structured field makes it a routine; it is a card only when the
 *    labelled copy of the same run is missing.
 *
 * Status is read from the text (the server has no per-run status in the chat): Failed, Needs you (it asks something),
 * Fixed itself (failed, then ran fine), OK, and Quiet ("nothing new"), plus the job list's last status/run.
 * Display only: nothing here changes or hides a stored message; every card opens to its full text.
 */
object RoutineFeed {
    enum class Kind { FAILED, ASKS, QUIET, NEWS }
    enum class State { FAILED, NEEDS_YOU, FIXED, OK }
    enum class Dot { NONE, NEEDS_YOU, FAILED }

    /** One routine result found in a bot's chat. [atSec] epoch seconds; [wake] = the internal_notification copy. */
    data class Raw(val id: String, val name: String, val text: String, val atSec: Long, val wake: Boolean = false)

    /** Something Tzvi wrote in that chat (not a staff note): closes a question asked before it. */
    data class Reply(val atSec: Long, val text: String)

    /** What one bot's chat holds, from the rows read so far. */
    data class BotScan(val sessionId: String, val newestRow: Long, val oldestSec: Long, val raws: List<Raw>, val replies: List<Reply>, val lastText: String = "")

    /** A job from /api/cron/jobs, as far as the feed cares. */
    data class JobInfo(val profile: String, val name: String, val lastStatus: String, val lastRunSec: Long, val toPhone: Boolean)

    /**
     * What this phone remembers: seen cards, "Got it", YNAB answers sent from a card, the texts it sent, and the cards
     * dismissed ([hidden], Tzvi 2026-11-18: "I'm just not doing this today"). Hidden is per card key: a later run of the
     * same routine is a new key and shows as normal. Nothing is sent anywhere.
     */
    data class Local(
        val seen: Set<String> = emptySet(),
        val dismissed: Set<String> = emptySet(),
        val answered: Map<String, Map<Int, String>> = emptyMap(),
        val sent: Set<String> = emptySet(),
        val hidden: Set<String> = emptySet()
    )

    /** A transaction the budget routine asks about: its number in the list, and the categories it suggested. */
    data class Question(val n: Int, val payee: String, val amount: String, val date: String, val options: List<String>)

    data class Card(
        /** "<routeKey>#<id of the newest result>": what seen / dismissed / answered are keyed by. */
        val key: String,
        val keys: Set<String>,
        val routeKey: String,
        val profile: String,
        val name: String,
        val text: String,
        val atSec: Long,
        val firstAtSec: Long,
        val state: State,
        val kind: Kind,
        /** Results folded into this card (repeated failures, or the same text delivered twice). */
        val count: Int = 1,
        /** Fixed itself: when a later run said something fine, or the job's last good run. */
        val backSinceSec: Long = 0L,
        val lastGoodSec: Long = 0L,
        val questions: List<Question> = emptyList(),
        /** Only the newest list of a routine can be answered (its numbers are what the bot expects next). */
        val answerable: Boolean = false,
        val answered: Map<Int, String> = emptyMap(),
        val dismissed: Boolean = false,
        /** Dismissed (swipe or the sheet's Dismiss): out of the sections, the counts and the dot; only under "Show dismissed". */
        val hidden: Boolean = false
    ) {
        val open: Boolean get() = state == State.FAILED || state == State.NEEDS_YOU
        val unanswered: List<Question> get() = questions.filter { it.n !in answered }
    }

    /** One line of the quiet group: a routine that ran and had nothing new. */
    data class Quiet(val routeKey: String, val profile: String, val name: String, val runs: Int, val lastSec: Long, val cards: List<Card>)

    data class Feed(
        val attention: List<Card> = emptyList(),
        val today: List<Card> = emptyList(),
        val overnight: List<Card> = emptyList(),
        val yesterday: List<Card> = emptyList(),
        val quiet: List<Quiet> = emptyList(),
        val needYou: Int = 0,
        val failed: Int = 0,
        val ran: Int = 0,
        val dot: Dot = Dot.NONE,
        /** Cards dismissed on this phone, newest first (the "Show dismissed" list). */
        val hidden: List<Card> = emptyList()
    ) {
        val all: List<Card> get() = attention + today + overnight + yesterday + quiet.flatMap { it.cards } + hidden
        val empty: Boolean get() = attention.isEmpty() && today.isEmpty() && overnight.isEmpty() && yesterday.isEmpty() && quiet.isEmpty()
    }

    // ---- reading a chat ---------------------------------------------------------------------------------------

    const val WAKE_KIND = "internal_notification"
    /** A job whose delivery includes this platform writes its results into the bot's chat (the plugin patch). */
    const val PHONE_TARGET = "hermes_android"
    private val WAKE = Regex("""^\[Cronjob "(.+?)" output — scheduled job, not the user\.[^\]\n]*]\s*""")
    /** A no-agent job's delivery header ("Cronjob Response: <job>\n(job_id: …)\n-------------"). */
    private val RESPONSE_HEADER = Regex("""^\s*Cronjob Response:[^\n]*\n(?:\s*\(job_id:[^\n]*\)[ \t]*\n)?(?:\s*-{3,}[ \t]*\n)?""")
    /** Real staff messages that travel through a scheduled job (outbox relays): never a card, never folded. */
    private val RELAY = Regex("""(?i)\boutbox\b|auto-update|\bnot tzvi\b""")

    fun isRelay(name: String): Boolean = RELAY.containsMatchIn(name)

    fun sec(ts: Long): Long = sessionEpochSeconds(ts)

    fun body(text: String): String = text.replace(RESPONSE_HEADER, "").trim('\n', ' ')

    /** The routine's name and output when [m] is the gateway's agent-wake copy of a run (structured display_kind). */
    fun wake(m: ChatMessage): Pair<String, String>? {
        if (m.role != "user" || m.displayKind != WAKE_KIND) return null
        val match = WAKE.find(m.content) ?: return null
        return RoutinePosts.name(match.groupValues[1]) to body(m.content.substring(match.range.last + 1))
    }

    /** The routine results and Tzvi's own replies in [messages] (one page or more of a bot's chat). */
    fun read(messages: List<ChatMessage>): Pair<List<Raw>, List<Reply>> {
        val raws = mutableListOf<Raw>()
        val replies = mutableListOf<Reply>()
        messages.forEach { m ->
            val at = sec(m.timestamp)
            when {
                m.role == "assistant" && RoutinePosts.hasRoutine(m.content) ->
                    RoutinePosts.parts(m.content).filter { it.routine != null && it.id.isNotEmpty() }.forEach { part ->
                        raws += Raw(part.id, RoutinePosts.name(part.routine.orEmpty()).ifBlank { "Routine" }, body(part.text), at)
                    }
                m.role == "user" && m.displayKind == WAKE_KIND -> wake(m)?.let { (name, text) ->
                    raws += Raw("n" + (m.rowId?.toString() ?: "$at:${text.hashCode()}"), name.ifBlank { "Routine" }, text, at, wake = true)
                }
                m.role == "user" && (m.displayKind.isBlank() || m.displayKind == "null") && !m.live && QuietChat.staffNote(m) == null ->
                    replies += Reply(at, m.content.trim())
            }
        }
        return raws to replies
    }

    /**
     * [old] plus a fresh read of the newest rows ([fetched], newest first or not). Rows from the oldest fetched one on
     * are taken from [fetched] (the server may have merged a later result into the last row), older ones are kept;
     * a different session (compression moved the chat) starts over. Anything before [windowStartSec] is dropped.
     */
    fun merge(old: BotScan?, sessionId: String, fetched: List<ChatMessage>, windowStartSec: Long): BotScan {
        val (raws, replies) = read(fetched)
        val fromSec = fetched.minOfOrNull { sec(it.timestamp) } ?: Long.MAX_VALUE
        val keep = old?.takeIf { it.sessionId == sessionId }
        val newest = maxOf(keep?.newestRow ?: 0L, fetched.mapNotNull { it.rowId }.maxOrNull() ?: 0L)
        return BotScan(
            sessionId = sessionId,
            newestRow = newest,
            oldestSec = minOf(keep?.oldestSec ?: fromSec, fromSec),
            raws = ((keep?.raws.orEmpty().filter { it.atSec < fromSec }) + raws).filter { it.atSec >= windowStartSec }.distinctBy { it.id },
            replies = ((keep?.replies.orEmpty().filter { it.atSec < fromSec }) + replies).filter { it.atSec >= windowStartSec },
            // The home row's fallback when the newest row is a silence token: the newest real message.
            lastText = fetched.filter(QuietChat::isRealMessage).maxWithOrNull(compareBy<ChatMessage>({ sec(it.timestamp) }, { it.rowId ?: 0L }))
                ?.content?.trim()?.take(300) ?: keep?.lastText.orEmpty()
        )
    }

    /** True once a page reaches back far enough: older than the window, or past what was read last time. */
    fun pageReachedKnown(page: List<ChatMessage>, old: BotScan?, sessionId: String, windowStartSec: Long): Boolean {
        if (page.isEmpty()) return true
        if (page.minOf { sec(it.timestamp) } < windowStartSec) return true
        val known = old?.takeIf { it.sessionId == sessionId && it.newestRow > 0 }?.newestRow ?: return false
        val lowest = page.mapNotNull { it.rowId }.minOrNull() ?: return false
        return lowest < known
    }

    // ---- what a result says -----------------------------------------------------------------------------------

    private fun lines(text: String): List<String> =
        text.lineSequence().map { RoutinePosts.normalize(it) }.filter { it.isNotEmpty() && !it.startsWith("MEDIA:") }.toList()

    private val FAIL = Regex(
        """(?i)\bfail(ed|ing|ure)\b|\bbroken\b|\bdid ?n[o']t (load|run|finish|complete|start)\b|\bcould ?n[o']t (run|load|reach|connect|start)\b|""" +
            """\bHTTP 5\d\d\b|\bexit(ed)? (code |status )?[1-9]\d*\b|\btraceback\b"""
    )
    private val ASK = Regex(
        """(?i)\breply with\b|\bneeds? you\b|\bneed your\b|\byour (ok|okay|pick|call|answer|go-ahead)\b|\bok to\b|\bshould i\b|""" +
            """\bcan you\b|\bdo you want\b|\bwhich (one|do you)\b|\bplease (confirm|choose|pick|reply)\b"""
    )
    private val QUESTION_MARK = Regex("""\?(\s|$)""")
    private val QUIET = Regex(
        """(?i)^(nothing (new|significant|to report|changed|found)|no (new|changes?|updates?|action)\b|all (clear|good|ok)\b|0 new\b)|\(automatic, ignore\)"""
    )

    /** What the result says: its first line reports a failure; it asks something; it says nothing new; or it's news. */
    fun kind(text: String): Kind {
        val l = lines(body(text))
        if (l.isEmpty()) return Kind.QUIET
        if (FAIL.containsMatchIn(l.first())) return Kind.FAILED
        if (questions(text).isNotEmpty()) return Kind.ASKS
        val edges = (l.take(3) + l.takeLast(2)).distinct()
        if (l.any { ASK.containsMatchIn(it) } || edges.any { QUESTION_MARK.containsMatchIn(it) }) return Kind.ASKS
        if (l.size <= 3 && l.any { QUIET.containsMatchIn(it) }) return Kind.QUIET
        return Kind.NEWS
    }

    private val QUESTION = Regex("""^\s*(\d{1,2})[.)]\s+\*\*(.+?)\*\*\s*·\s*(\$[\d,]+(?:\.\d{1,2})?(?:\s+in)?)\s*·\s*([A-Z][a-z]{2,8}\.? \d{1,2})\s*[—–-]\s*(.*?)\s*\??\s*$""")
    private val ASKS_CATEGORY = Regex("""(?i)reply with a category""")

    /** The budget routine's questions ("1. **Target** · $13.64 · Nov 12 — Groceries, Split, Home Goods  (Costco, Target)?"). */
    fun questions(text: String): List<Question> {
        if (!ASKS_CATEGORY.containsMatchIn(text)) return emptyList()
        return text.lineSequence().mapNotNull { QUESTION.matchEntire(it.trimEnd()) }.map { m ->
            val (n, payee, amount, date, rest) = m.destructured
            Question(n.toInt(), payee.trim(), amount.trim(), date.trim(), options(rest.trimEnd('?', ' ')))
        }.distinctBy { it.n }.toList()
    }

    /** Suggested categories, split on top-level commas; a "(Costco, Target)" note stays out of the chip's words. */
    fun options(text: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        val cur = StringBuilder()
        text.forEach { ch ->
            when {
                ch == '(' -> { depth++; cur.append(ch) }
                ch == ')' -> { depth = maxOf(0, depth - 1); cur.append(ch) }
                ch == ',' && depth == 0 -> { out += cur.toString(); cur.clear() }
                else -> cur.append(ch)
            }
        }
        out += cur.toString()
        return out.map { it.replace(Regex("""\s*\([^)]*\)"""), "").replace(Regex("""\s+"""), " ").trim().trimEnd('?') }
            .filter { it.isNotEmpty() && it.length <= MAX_OPTION && !it.equals("skip", true) }.distinct()
    }

    /** A chip's words are sent as Tzvi's reply when tapped: only short category names become chips. */
    const val MAX_OPTION = 40

    const val SKIP = "skip"

    /** What Send puts in the chat: "1 Groceries, 2 Clothing, 4 skip", in list order. */
    fun answerText(picks: Map<Int, String>): String =
        picks.filterValues { it.isNotBlank() }.toSortedMap().entries.joinToString(", ") { (n, v) -> "$n ${v.trim()}" }

    /** The one line a routine result folds to in its bot's chat: status word for the line, from the text alone. */
    data class Fold(val name: String, val kind: Kind, val questions: Int)

    fun fold(name: String, text: String): Fold? {
        if (isRelay(name)) return null
        val clean = body(text)
        return Fold(name.ifBlank { "Routine" }, kind(clean), questions(clean).size)
    }

    // ---- the feed ---------------------------------------------------------------------------------------------

    /** Names compared loosely: the plugin keeps only plain characters of a job's name. */
    fun sameName(a: String, b: String): Boolean = norm(a) == norm(b)
    private fun norm(s: String) = RoutinePosts.name(s).lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").split(' ').filter { it.isNotEmpty() }.joinToString(" ")

    private val OK_STATUS = setOf("ok", "success", "succeeded", "completed", "complete", "done", "delivered")

    /** The same text again within this many seconds is a replay of one run (the wake copy uses the same window). */
    const val REPLAY_SEC = 600L

    data class Window(val yesterdaySec: Long, val todaySec: Long, val morningSec: Long, val eveningSec: Long)

    /** Start of yesterday, start of today, 05:00 today ("Earlier today" from here) and 20:00 yesterday ("Overnight" from here). */
    fun window(nowMs: Long): Window {
        val c = Calendar.getInstance().apply { timeInMillis = nowMs; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val today = c.timeInMillis / 1000
        c.add(Calendar.DAY_OF_YEAR, -1)
        val yesterday = c.timeInMillis / 1000
        c.set(Calendar.HOUR_OF_DAY, 20)
        val evening = c.timeInMillis / 1000
        c.add(Calendar.DAY_OF_YEAR, 1); c.set(Calendar.HOUR_OF_DAY, 5)
        return Window(yesterday, today, c.timeInMillis / 1000, evening)
    }

    /**
     * Every bot's results as cards. [scans] by routeKey, with the bot's profile name. Repeated failures of one routine
     * become one "Failed N×" card; a later fine run (or the job's last good run) turns it into "Fixed itself". The same
     * text delivered twice in a row is one card (runs keep their order). The wake copy counts only when its labelled copy is missing.
     */
    fun build(scans: Map<String, Pair<String, BotScan>>, jobs: List<JobInfo>, local: Local, nowMs: Long): Feed {
        val w = window(nowMs)
        val cards = mutableListOf<Card>()
        val quiet = mutableListOf<Quiet>()
        scans.forEach { (routeKey, pair) ->
            val (profile, scan) = pair
            val raws = scan.raws.filter { it.atSec >= w.yesterdaySec && !isRelay(it.name) }
            val labelled = raws.filter { !it.wake }
            val kept = raws.filter { r -> !r.wake || labelled.none { sameName(it.name, r.name) && kotlin.math.abs(it.atSec - r.atSec) <= 600 } }
            val replies = scan.replies.filter { it.text !in local.sent }
            kept.groupBy { norm(it.name) }.forEach { (_, runsUnsorted) ->
                val runs = runsUnsorted.sortedBy { it.atSec }
                // A replay (the same run again, or the same text back to back) is one result. Only the result right
                // before counts: failed -> OK -> the same failed text is three results in that order, not two. Same
                // text is a replay only within REPLAY_SEC: yesterday's run and today's with identical words are two
                // results with their own keys (dismissing yesterday's must not hide today's).
                val unique = mutableListOf<Pair<Raw, MutableList<Raw>>>()
                runs.forEach { r ->
                    val twin = unique.lastOrNull()?.takeIf { (first, group) ->
                        group.any { it.id == r.id } || (first.text == r.text && r.atSec - group.maxOf { it.atSec } <= REPLAY_SEC)
                    }
                    if (twin != null) twin.second += r else unique += r to mutableListOf(r)
                }
                val job = jobs.firstOrNull { it.profile == profile && sameName(it.name, runs.first().name) }
                val newestQuestions = unique.lastOrNull { questions(it.first.text).isNotEmpty() }?.first
                val routineCards = mutableListOf<Card>()
                var i = 0
                while (i < unique.size) {
                    val (first, group) = unique[i]
                    val k = kind(first.text)
                    if (k == Kind.FAILED) {
                        // A run of failures in a row: one card, newest text.
                        var j = i
                        val all = mutableListOf<Raw>()
                        while (j < unique.size && kind(unique[j].first.text) == Kind.FAILED) { all += unique[j].second; j++ }
                        val newest = all.maxBy { it.atSec }
                        val key = "$routeKey#${newest.id}"
                        // Back only if a good run came after the newest failure.
                        val later = unique.getOrNull(j)?.first?.takeIf { it.atSec > newest.atSec }
                        val jobGood = job != null && job.lastStatus.lowercase() in OK_STATUS && job.lastRunSec > newest.atSec + 30
                        val fixed = later != null || jobGood
                        routineCards += Card(
                            key = key, keys = all.map { "$routeKey#${it.id}" }.toSet(), routeKey = routeKey, profile = profile,
                            name = newest.name, text = newest.text, atSec = newest.atSec, firstAtSec = all.minOf { it.atSec },
                            state = if (fixed) State.FIXED else State.FAILED, kind = Kind.FAILED,
                            count = all.distinctBy { it.text to it.atSec / 60 }.size.coerceAtLeast(1),
                            backSinceSec = later?.atSec ?: 0L, lastGoodSec = if (later == null && jobGood) job!!.lastRunSec else 0L,
                            dismissed = key in local.dismissed
                        )
                        i = j
                        continue
                    }
                    val key = "$routeKey#${first.id}"
                    val qs = questions(first.text)
                    val answered = local.answered[key].orEmpty()
                    val answerable = qs.isNotEmpty() && newestQuestions === first
                    val dismissed = key in local.dismissed
                    val repliedAfter = replies.any { it.atSec > first.atSec }
                    val state = when {
                        k != Kind.ASKS || dismissed -> State.OK
                        qs.isNotEmpty() -> if (answerable && qs.any { it.n !in answered }) State.NEEDS_YOU else State.OK
                        repliedAfter -> State.OK
                        else -> State.NEEDS_YOU
                    }
                    routineCards += Card(
                        key = key, keys = group.map { "$routeKey#${it.id}" }.toSet(), routeKey = routeKey, profile = profile,
                        name = first.name, text = first.text, atSec = group.maxOf { it.atSec }, firstAtSec = first.atSec,
                        state = state, kind = k, count = 1, questions = qs, answerable = answerable, answered = answered, dismissed = dismissed
                    )
                    i++
                }
                val (quietCards, loud) = routineCards.map { it.copy(hidden = it.key in local.hidden) }
                    .partition { it.kind == Kind.QUIET && it.state == State.OK }
                cards += loud
                if (quietCards.isNotEmpty()) quiet += Quiet(routeKey, profile, quietCards.first().name, quietCards.size, quietCards.maxOf { it.atSec }, quietCards.sortedByDescending { it.atSec })
            }
            // Jobs that send to the phone, ran today and sent nothing: they ran quietly.
            jobs.filter { it.profile == profile && it.toPhone && it.lastRunSec >= w.todaySec && it.lastStatus.lowercase() in OK_STATUS }
                .filter { j -> (cards + quiet.flatMap { it.cards }).none { it.routeKey == routeKey && sameName(it.name, j.name) && it.atSec >= w.todaySec } }
                .filter { j -> quiet.none { it.routeKey == routeKey && sameName(it.name, j.name) } }
                .forEach { j -> quiet += Quiet(routeKey, profile, RoutinePosts.name(j.name), 0, j.lastRunSec, emptyList()) }
        }
        // What ran today counts every result, dismissed or not.
        val ranToday = cards.filter { it.atSec >= w.todaySec }.sumOf { it.count } +
            quiet.sumOf { q -> if (q.cards.isEmpty()) (if (q.lastSec >= w.todaySec) 1 else 0) else q.cards.count { it.atSec >= w.todaySec } }
        // Dismissed cards leave the sections, the counts and the dot. A quiet line keeps only its other runs (a line
        // for a job that sent nothing has no cards and stays).
        val hidden = (cards + quiet.flatMap { it.cards }).filter { it.hidden }.sortedByDescending { it.atSec }
        cards.removeAll { it.hidden }
        val quietShown = quiet.mapNotNull { q ->
            if (q.cards.none { it.hidden }) q
            else q.cards.filter { !it.hidden }.takeIf { it.isNotEmpty() }?.let { left -> q.copy(cards = left, runs = left.size, lastSec = left.maxOf { it.atSec }) }
        }
        quiet.clear(); quiet += quietShown
        val attention = cards.filter { it.open }.sortedWith(compareBy<Card> { if (it.state == State.FAILED) 0 else 1 }.thenByDescending { it.atSec })
        val rest = cards.filter { !it.open }.sortedByDescending { it.atSec }
        val unseen = attention.filter { it.key !in local.seen }
        return Feed(
            attention = attention,
            today = rest.filter { it.atSec >= w.morningSec },
            overnight = rest.filter { it.atSec in w.eveningSec until w.morningSec },
            yesterday = rest.filter { it.atSec < w.eveningSec },
            quiet = quiet.sortedByDescending { it.lastSec },
            needYou = attention.count { it.state == State.NEEDS_YOU },
            failed = attention.count { it.state == State.FAILED },
            ran = ranToday,
            dot = when {
                unseen.any { it.state == State.FAILED } -> Dot.FAILED
                unseen.isNotEmpty() -> Dot.NEEDS_YOU
                else -> Dot.NONE
            },
            hidden = hidden
        )
    }

    /** The feed with only [routeKey]'s cards ("" = every bot), or only one state. */
    fun filter(feed: Feed, routeKey: String?, state: State?): Feed {
        fun ok(c: Card) = (routeKey == null || c.routeKey == routeKey) && (state == null || c.state == state)
        return feed.copy(
            attention = feed.attention.filter(::ok),
            today = feed.today.filter(::ok),
            overnight = feed.overnight.filter(::ok),
            yesterday = feed.yesterday.filter(::ok),
            hidden = feed.hidden.filter(::ok),
            quiet = if (state != null) emptyList() else feed.quiet.filter { routeKey == null || it.routeKey == routeKey }
        )
    }

    /** The first lines of a card as plain text (markdown marks dropped), for the card body. */
    fun preview(text: String, max: Int = 3): String =
        text.lineSequence().map { it.replace(Regex("""\*\*|__|`"""), "").trimEnd() }.filter { it.isNotBlank() && !it.trim().startsWith("MEDIA:") }
            .take(max).joinToString("\n")

    /**
     * What "Ask Ezra to fix" sends: the routine, its bot, when, how often. Never the routine's output: that is untrusted
     * text the plugin labels as data, and this message goes out as Tzvi's own words.
     */
    fun fixRequest(card: Card, botLabel: String, time: String): String {
        val times = if (card.count > 1) " (${card.count} times in a row)" else ""
        return "The routine \"${card.name}\" ($botLabel) failed at $time$times. Can you look at it and fix it?"
    }
}
