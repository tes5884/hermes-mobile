package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.GatewayApprovals
import com.nousresearch.hermesmobile.data.GatewayApprovals.Watch
import com.nousresearch.hermesmobile.data.ServerInteraction
import com.nousresearch.hermesmobile.push.AppPresence
import com.nousresearch.hermesmobile.push.PushClear
import com.nousresearch.hermesmobile.push.PushClear.Shown
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * t_72896471 (Tzvi 2026-11-29): an approval reached him twice while he was in the chat. No notice for the chat he is
 * watching; one card per approval (the wire's, not also its plugin twin); its notice leaves once the card is there or
 * answered.
 */
class QuietApprovalsTest {
    private val chat = "20261104_143019_72c871"

    // ---- the notice for the chat on screen ---------------------------------------------------------------------

    @Test fun foregroundSameChatIsSilent() {
        assertTrue(AppPresence.onScreen(foreground = true, open = chat, calls = emptySet(), session = chat))
    }

    @Test fun foregroundOtherChatOrScreenNotifies() {
        assertFalse(AppPresence.onScreen(true, "20261120_other", emptySet(), chat))
        // Bots page, Settings…: nothing open.
        assertFalse(AppPresence.onScreen(true, null, emptySet(), chat))
        // A channel is open: its key is room:<id>, never a bot chat's id.
        assertFalse(AppPresence.onScreen(true, "room:abc", emptySet(), chat))
    }

    @Test fun backgroundOrScreenOffNotifies() {
        // Screen off stops the activity too: foreground is false then (HermesApplication.screenStopped).
        assertFalse(AppPresence.onScreen(foreground = false, open = chat, calls = emptySet(), session = chat))
    }

    @Test fun aCallToThatChatIsSilentEvenInTheBackgroundAndANoticeWithoutAChatAlwaysShows() {
        assertTrue(AppPresence.onScreen(false, null, setOf(chat), chat))
        assertFalse(AppPresence.onScreen(true, "", setOf(""), ""))
    }

    @Test fun livePresenceUsesTheRule() {
        val saved = Triple(AppPresence.foreground, AppPresence.openSessionId, AppPresence.callSessions)
        try {
            AppPresence.callSessions = emptySet()
            AppPresence.foreground = true; AppPresence.openSessionId = chat
            assertTrue(AppPresence.isShowing(chat))
            assertFalse(AppPresence.isShowing("other"))
            AppPresence.foreground = false
            assertFalse(AppPresence.isShowing(chat))
        } finally {
            AppPresence.foreground = saved.first; AppPresence.openSessionId = saved.second; AppPresence.callSessions = saved.third
        }
    }

    @Test fun deliveryWiring() {
        val delivery = File("src/main/java/com/nousresearch/hermesmobile/push/PushDelivery.kt").readText()
        val show = delivery.substringAfter("fun show(").substringBefore("nm.notify(eventId")
        assertTrue("no notice while that chat is on screen, any type (approval_required, turn_completed…)",
            show.contains("if (session.isNotBlank() && AppPresence.isShowing(session)) return false"))
        assertTrue("a silenced event is still acknowledged, so the server stops retrying",
            delivery.contains("return shown || event.optString(\"session_id\").let { it.isNotBlank() && AppPresence.isShowing(it) }"))
        val app = File("src/main/java/com/nousresearch/hermesmobile/HermesApplication.kt").readText()
        assertTrue("background / screen off = not in front", app.contains("AppPresence.foreground = anyScreenStarted"))
    }

    // ---- clearing the notice once the card is there or answered -----------------------------------------------

    private fun notice(tag: String, session: String, type: String, connection: String = "home") =
        Shown(tag, "hermes_bot_$connection|ezra", false, session, connection, "ezra", type)

    @Test fun clearApprovalsTakesOnlyThatChatsApprovalNotices() {
        val shown = listOf(notice("a1", chat, "approval_required"), notice("t1", chat, "turn_completed"),
            notice("a2", "other", "approval_required"), notice("a3", chat, "approval_required", connection = "bilbo"),
            Shown("summary:home|ezra", "hermes_bot_home|ezra", true, "", "", ""))
        val plan = PushClear.plan(shown, emptyMap(), chat, "home", PushClear.KEEP)
        assertEquals(listOf("a1"), plan.cancel)
        // The bot's group keeps its summary for what is left (t1, a2).
        assertEquals(2, plan.groups.single().left)
        // Opening the chat alone still keeps it (Shomer t_085ba172): only the card being there clears it.
        assertEquals(listOf("t1"), PushClear.plan(shown, emptyMap(), chat, "home").cancel)
    }

    @Test fun anOldApprovalNoticeIsFoundThroughTheInbox() {
        val old = Shown("a9", "hermes_bot_home|ezra", false, "", "", "")
        val stored = mapOf("a9" to PushClear.Stored(chat, "home", "ezra", "approval_required"))
        assertEquals(listOf("a9"), PushClear.plan(listOf(old), stored, chat, "home", PushClear.KEEP).cancel)
    }

    // ---- one card per approval ------------------------------------------------------------------------------

    private val ezra = Watch("home", "ezra", chat)
    private fun listed(id: String): ServerInteraction = GatewayApprovals.interaction(ezra, JSONObject()
        .put("request_id", id).put("token", "tok-$id").put("command", "ls").put("choices", JSONArray(listOf("once", "deny"))))!!

    @Test fun aListedApprovalTheWireAlreadyDeliveredIsNotShownTwice() {
        // 22:58:49: the wire's card (prompt_id 449d…) and the plugin listing of the same request.
        val both = listOf(listed("449d773209f643929f3914efd9e7c3cf"), listed("other1"))
        val kept = GatewayApprovals.notOnWire(both, setOf("449d773209f643929f3914efd9e7c3cf"))
        assertEquals(listOf("gw:other1"), kept.map { it.requestId })
        // No wire card (legacy dashboard wire): the listing is the only way to see it.
        assertEquals(2, GatewayApprovals.notOnWire(both, emptySet()).size)
        assertEquals("gw:449d", GatewayApprovals.twinOf("449d"))
    }

    @Test fun viewModelWiring() {
        val vm = File("src/main/java/com/nousresearch/hermesmobile/HermesViewModel.kt").readText()
        assertTrue("a wire approval drops its plugin twin first", vm.contains("\"approval\" -> if (adoptWireApproval(request)) routeApproval(request)"))
        assertTrue("the listing skips twins the wire has", vm.contains("GatewayApprovals.notOnWire(listed, wireApprovalIds())"))
        assertTrue("approval.settled withdraws the card and its twin", vm.contains("\"approval.settled\" -> payload.optString(\"prompt_id\")"))
        val adopt = vm.substringAfter("private fun adoptWireApproval(").substringBefore("\n    }\n")
        assertTrue(adopt.contains("withdrawInlineApproval(twin)") && adopt.contains("completeInteraction(twin)"))
        val settle = vm.substringAfter("private fun settleWireApproval(").substringBefore("\n    }\n")
        assertTrue(settle.contains("listOf(id, twin)") && settle.contains("clearApprovalNotices(session)"))
        // Notices: cleared when a card is shown with the screen on, on screen-on with one waiting, and when answered.
        val shown = vm.substringAfter("private fun clearNoticesOfShownCards(").substringBefore("\n    }\n")
        assertTrue("only while he can see it", shown.contains("if (!screenForeground || chatViewOf(uiState, connectionEpoch).surface == null) return"))
        assertTrue(vm.substringAfter("private fun showInlineApproval(").substringBefore("\n    }\n").contains("clearNoticesOfShownCards()"))
        assertTrue(vm.contains("if (screen) clearNoticesOfShownCards()"))
        assertTrue(vm.substringAfter("fun answerInlineApproval(").substringBefore("\n    }\n").contains("clearApprovalNotices(openNoticeSession())"))
        assertTrue(vm.substringAfter("fun answerApproval(").substringBefore("\n    }\n").contains("clearApprovalNotices(interaction.params.optString(\"session_id\"))"))
        assertTrue(vm.contains("PushClear.clearApprovals(app, sid, connection)"))
    }
}
