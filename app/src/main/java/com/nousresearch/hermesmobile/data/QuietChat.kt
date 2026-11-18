package com.nousresearch.hermesmobile.data

/**
 * Chat-view cleanup (Tzvi 2026-11-18). Display only: stored history, sync and the server's unread flag are untouched.
 *
 * 1. A reply that is only a silence token ([SILENT], NO_REPLY, [NO_REPLY]) is not drawn; when nothing else in its
 *    turn was said, the turn's tool steps ("Tools: N") go with it.
 * 2. A staff -> bot message (ping-ezra, a bot DM, a board notice) becomes one thin line that opens to the full text.
 */
object QuietChat {
    private val SILENCE = setOf("[SILENT]", "NO_REPLY", "[NO_REPLY]")

    fun isSilentReply(m: ChatMessage): Boolean =
        m.role == "assistant" && m.attachments.isEmpty() && m.content.trim() in SILENCE

    /** An assistant row that says something (not a silence token, not a reasoning/tool-call-only step). */
    private fun saysSomething(m: ChatMessage) =
        m.role == "assistant" && !isSilentReply(m) && (m.content.isNotBlank() || m.attachments.isNotEmpty())

    /** A step that only feeds the activity pill: a tool row, or an assistant row with no words of its own. */
    private fun isStep(m: ChatMessage) = (m.displayKind.isBlank() || m.displayKind == "null") &&
        (m.role == "tool" || (m.role == "assistant" && m.content.isBlank() && m.attachments.isEmpty()))

    /** [messages] without silent replies; a turn (rows after a user message) whose only answer was silence also loses its steps. */
    fun hideSilent(messages: List<ChatMessage>): List<ChatMessage> {
        if (messages.none(::isSilentReply)) return messages
        val out = ArrayList<ChatMessage>(messages.size)
        var turn = ArrayList<ChatMessage>()
        fun flush() {
            val silentOnly = turn.any(::isSilentReply) && turn.none(::saysSomething)
            turn.filterTo(out) { !isSilentReply(it) && !(silentOnly && isStep(it)) }
            turn = ArrayList()
        }
        messages.forEach { m ->
            if (m.role == "user") { flush(); out += m } else turn += m
        }
        flush()
        return out
    }

    /** A collapsed staff -> bot line: who sent it ("Board" for board notices) and the one-line text. */
    data class StaffNote(val sender: String, val summary: String, val board: Boolean)

    private val PING = Regex("""^Message from (.+?) \(ping-[\w-]+\):\s*""", RegexOption.DOT_MATCHES_ALL)
    private val BOT_DM = Regex("""^Message from 🤖 (.+?) \(@[\w-]+\):\s*""", RegexOption.DOT_MATCHES_ALL)
    private val KANBAN_TASK = Regex("""^\[kanban] Task\b""")
    private val KANBAN_DONE = Regex("""^✔ (?:\[[^\]\s]+] )?@\S+ Kanban\b""")
    private val TASK_ID = Regex("""\bt_[0-9A-Za-z]+\b""")
    const val SNIPPET = 60

    /**
     * The fold is a guess from the text alone: stored rows carry no sender, so a message Tzvi types that starts the same
     * way looks the same (Shomer t_d5e6afa5). So it never hides anything: a row with files is never folded, and opening a
     * fold draws the ordinary bubble (text, files, edit, copy), not a copy of the text.
     */
    fun staffNote(m: ChatMessage): StaffNote? {
        if (m.role != "user" || m.live || m.attachments.isNotEmpty() || m.refs.isNotEmpty()) return null
        val text = m.content.trimStart()
        listOf(PING, BOT_DM).forEach { re ->
            re.find(text)?.let { match -> return StaffNote(match.groupValues[1].trim(), snippet(text.substring(match.range.last + 1)), false) }
        }
        val kanbanTask = KANBAN_TASK.containsMatchIn(text)
        if (kanbanTask || KANBAN_DONE.containsMatchIn(text)) {
            val id = TASK_ID.find(text)?.value
            val done = if (kanbanTask) Regex("""\bcompleted\b""").containsMatchIn(text.lineSequence().first()) else true
            val summary = if (id != null && done) "$id done" else snippet(text)
            return StaffNote("Board", summary, true)
        }
        return null
    }

    /** First line, cut to about [SNIPPET] characters. */
    fun snippet(text: String): String {
        val line = text.trim().lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return if (line.length <= SNIPPET) line else line.take(SNIPPET).trimEnd() + "…"
    }

    /** "Otto → Ezra · text", or "Board · t_xxx done". */
    fun label(note: StaffNote, bot: String): String =
        if (note.board) "Board · ${note.summary}" else "${note.sender} → $bot · ${note.summary}".trimEnd(' ', '·')

    private val ROUTINE_PREVIEW = Regex("""^\[(?:End of )?automated routine result id=[0-9a-f]{0,8}(?::\s*"([^"\n]*))?""", RegexOption.IGNORE_CASE)
    private val WAKE_PREVIEW = Regex("""^\[Cronjob "([^"\n]*)""")
    private val RESPONSE_PREVIEW = Regex("""^Cronjob Response:\s*([^\n(]*)""")

    /**
     * A bot's one-line preview (home row / tile), by the chat's own rules (Tzvi 2026-11-18): a silence token is no
     * message ("" = the row says Idle, or the caller's last real line); a routine result reads "Routine · <name>"; a
     * staff -> bot message reads by its fold label ("Otto → Ezra · …"); anything else is left as it is.
     */
    fun previewText(preview: String, bot: String, routineWord: String = "Routine"): String {
        val t = preview.trim()
        if (t in SILENCE) return ""
        listOf(ROUTINE_PREVIEW, WAKE_PREVIEW, RESPONSE_PREVIEW).forEach { re ->
            re.find(t)?.let { m ->
                val name = RoutinePosts.name(m.groupValues.getOrNull(1).orEmpty()).trim().trimEnd('…', '.').trim()
                return if (name.isBlank()) routineWord else "$routineWord · $name"
            }
        }
        staffNote(ChatMessage(role = "user", content = t))?.let { return label(it, bot) }
        return preview
    }

    /** The newest row a person would call a message: Tzvi's own, or a reply that is not a silence token. */
    fun isRealMessage(m: ChatMessage): Boolean = m.content.isNotBlank() && !m.live && when (m.role) {
        "user" -> m.displayKind.isBlank() || m.displayKind == "null"
        "assistant" -> !isSilentReply(m)
        else -> false
    }
}
