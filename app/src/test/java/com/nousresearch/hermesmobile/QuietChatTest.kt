package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.ChatMessage
import com.nousresearch.hermesmobile.data.ChatTimelineItem
import com.nousresearch.hermesmobile.data.QuietChat
import com.nousresearch.hermesmobile.data.chatTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietChatTest {
    private fun user(t: String, ts: Long) = ChatMessage(role = "user", content = t, timestamp = ts)
    private fun bot(t: String, ts: Long) = ChatMessage(role = "assistant", content = t, timestamp = ts)
    private fun tool(ts: Long) = ChatMessage(role = "tool", content = "ok", toolName = "terminal", timestamp = ts)

    @Test fun silentReplyAndItsToolPillAreHidden() {
        val msgs = listOf(
            user("hi", 1), bot("hello", 2),
            user("Message from Otto (ping-ezra): fyi", 3), ChatMessage(role = "assistant", content = "", reasoning = "think", timestamp = 4),
            tool(5), tool(6), bot("  [SILENT]\n", 7)
        )
        val shown = QuietChat.hideSilent(msgs)
        assertEquals(listOf(1L, 2L, 3L), shown.map { it.timestamp })
        val items = chatTimeline(shown)
        assertTrue(items.none { it is ChatTimelineItem.Activity })
    }

    @Test fun everyTokenIsSilentButWordsAreNot() {
        listOf("[SILENT]", "NO_REPLY", "[NO_REPLY]", " NO_REPLY ").forEach { assertTrue(it, QuietChat.isSilentReply(bot(it, 1))) }
        listOf("[SILENT] ok", "silent", "", "NO_REPLY.").forEach { assertTrue(it, !QuietChat.isSilentReply(bot(it, 1))) }
        assertTrue(!QuietChat.isSilentReply(user("[SILENT]", 1)))
        assertTrue(!QuietChat.isSilentReply(bot("[SILENT]", 1).copy(attachments = listOf("a.png"))))
    }

    @Test fun toolsStayWhenTheTurnAlsoSaidSomething() {
        val msgs = listOf(user("go", 1), bot("Checking", 2), tool(3), bot("[SILENT]", 4))
        val shown = QuietChat.hideSilent(msgs)
        assertEquals(listOf(1L, 2L, 3L), shown.map { it.timestamp })
    }

    @Test fun noSilenceLeavesTheListAlone() {
        val msgs = listOf(user("go", 1), tool(2), bot("done", 3))
        assertTrue(QuietChat.hideSilent(msgs) === msgs)
    }

    @Test fun staffNotesCollapse() {
        val ping = QuietChat.staffNote(user("Message from Otto (ping-ezra): the backup finished and the disk is at 61 percent, which is fine for now", 1))!!
        assertEquals("Otto", ping.sender)
        assertEquals("Otto → Ezra · the backup finished and the disk is at 61 percent, which is…", QuietChat.label(ping, "Ezra"))
        val dm = QuietChat.staffNote(user("Message from 🤖 Dixie (@dixie): disk status?", 1))!!
        assertEquals("Dixie → Ezra · disk status?", QuietChat.label(dm, "Ezra"))
        val board = QuietChat.staffNote(user("[kanban] Task t_cc19e9c5 completed. Summary: shipped", 1))!!
        assertEquals("Board · t_cc19e9c5 done", QuietChat.label(board, "Ezra"))
        val done = QuietChat.staffNote(user("✔ [default] @kit Kanban t_a8119500 done — Fix tiles\nsummary", 1))!!
        assertEquals("Board · t_a8119500 done", QuietChat.label(done, "Ezra"))
    }

    @Test fun ordinaryMessagesDoNotCollapse() {
        assertNull(QuietChat.staffNote(user("Message from me: hi", 1)))
        assertNull(QuietChat.staffNote(user("hello Ezra", 1)))
        assertNull(QuietChat.staffNote(bot("Message from Otto (ping-ezra): x", 1)))
        assertNull(QuietChat.staffNote(user("⏸ [default] @kit Kanban t_1 blocked: needs input", 1)))
    }

    /** Shomer t_d5e6afa5: Tzvi's own stored message that starts like a staff note keeps its files, edit and copy. */
    @Test fun ownerMessageLookingLikeStaffKeepsFilesAndActions() {
        val text = "Message from Otto (ping-ezra): please inspect"
        val withFile = user(text, 1).copy(attachments = listOf("/tmp/report.pdf"), refs = listOf("@file:/tmp/report.pdf"))
        assertNull(QuietChat.staffNote(withFile))
        assertNull(QuietChat.staffNote(user(text, 1).copy(attachments = listOf("/tmp/a.png"))))
        assertNull(QuietChat.staffNote(user(text, 1).copy(refs = listOf("@image:/tmp/a.png"))))
        // Text alone still folds, but opening the fold draws the ordinary bubble (with edit/copy), not a text copy.
        val src = java.io.File("src/main/java/com/nousresearch/hermesmobile/ui/screens/ChatThread.kt").readText()
        val row = src.substringAfter("private fun ChatTranscriptRow(").substringBefore("private fun StaffNoteRow(")
        assertTrue(row.contains("if (!noteOpen) return"))
        assertTrue(row.indexOf("if (!noteOpen) return") < row.indexOf("onEdit = if (editable)"))
        val noteRow = src.substringAfter("private fun StaffNoteRow(").substringBefore("\n}\n")
        assertTrue("the fold must not render the message itself", !noteRow.contains("content"))
    }
}
