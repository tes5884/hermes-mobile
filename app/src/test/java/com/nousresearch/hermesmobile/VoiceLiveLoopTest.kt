package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.LiveEvent
import com.nousresearch.hermesmobile.data.LiveFragment
import com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason
import com.nousresearch.hermesmobile.data.VoiceCallLoop.Phase
import com.nousresearch.hermesmobile.data.VoiceLive
import com.nousresearch.hermesmobile.data.VoiceLiveLoop
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A GPT-Live call's conversation (desktop use-voice-live-conversation.ts semantics), driven event by event. */
class VoiceLiveLoopTest {
    private class Fx : VoiceLiveLoop.Effects {
        val sent = mutableListOf<JSONObject>()
        val submitted = mutableListOf<Pair<String, String>>()
        val log = mutableListOf<String>()
        var channelUp = true
        var ended: EndReason? = null
        override fun send(event: String): Boolean { if (channelUp) sent += JSONObject(event); return channelUp }
        override fun setMicEnabled(enabled: Boolean) { log += "mic:$enabled" }
        override fun setVoiceAudible(audible: Boolean) { log += "voice:$audible" }
        override fun interruptTurn() { log += "interrupt" }
        override fun submit(prompt: String, voiceContext: String) { submitted += prompt to voiceContext }
        override fun phaseChanged(phase: Phase) {}
        override fun closeSession() { log += "close" }
        override fun ended(reason: EndReason) { ended = reason }

        fun said() = sent.filter { it.getString("type") == "session.commentary.append" }.map { it.getString("content") }
        fun thought() = sent.filter { it.getString("type") == "session.thinking.append" }.map { it.getString("content") }
    }

    private var clock = 1_000_000L
    private val fx = Fx()
    private val loop = VoiceLiveLoop(fx) { clock }
    private var ms = 0L

    private fun up(turnRunning: Boolean = false) {
        loop.start(turnRunning)
        loop.onEvent(LiveEvent.Started("sess"))
    }

    private fun user(text: String) { ms += 500; loop.onEvent(LiveEvent.Transcript(LiveFragment(true, text, ms, ms + 400))) }
    private fun voice(text: String) { ms += 500; loop.onEvent(LiveEvent.Transcript(LiveFragment(false, text, ms, ms + 400))) }
    private fun delegate(id: String) = loop.onEvent(LiveEvent.Delegation(id))
    private fun pass(millis: Long) { clock += millis; loop.onTick() }

    @Test fun aDelegationBecomesATurnAndTheReplyIsSpokenAsItStreams() {
        up()
        assertTrue(loop.connected)
        assertEquals(Phase.LISTENING, loop.phase)
        user("What's on my calendar today?")
        voice("Let me check.")
        delegate("del_1")
        assertEquals(1, fx.submitted.size)
        assertEquals("What's on my calendar today?", fx.submitted[0].first)
        assertEquals("User: What's on my calendar today?\nVoice assistant: Let me check.", fx.submitted[0].second)
        pass(2_000)
        assertEquals(Phase.THINKING, loop.phase)
        loop.onTurnStarted()
        loop.onTurnDelta("You have two meetings today. The first ")
        pass(250)
        assertEquals(listOf("You have two meetings today."), fx.said())
        assertEquals("del_1", fx.sent.last().getString("delegation_id"))
        loop.onTurnDelta("is at ten with Yanky.")
        loop.onTurnEnded()
        assertEquals(listOf("You have two meetings today.", "The first is at ten with Yanky."), fx.said())
        assertNull(loop.delegation)
        assertTrue(fx.thought().isEmpty())
    }

    @Test fun aNewRequestWhileHermesWorksStopsThatTurnAndWaitsForItToSettle() {
        up()
        user("Check the backups.")
        delegate("del_1")
        loop.onTurnStarted()
        loop.onTurnDelta("Checking the first server now. ")
        voice("On it.")
        user("Actually, check the router instead.")
        delegate("del_2")
        assertEquals(listOf("interrupt"), fx.log.filter { it == "interrupt" })
        assertEquals(1, fx.submitted.size)
        // The stopped turn's last words are not spoken as the new answer.
        loop.onTurnDelta("Second server fine. ")
        pass(250)
        assertTrue(fx.said().none { it.contains("Second server") })
        loop.onTurnEnded()
        assertEquals("Actually, check the router instead.", fx.submitted[1].first)
        loop.onTurnStarted()
        loop.onTurnDelta("The router is up.")
        loop.onTurnEnded()
        assertEquals("The router is up.", fx.said().last())
    }

    @Test fun aHeldRequestGoesAnywayAfterTheSettleWait() {
        up(turnRunning = true)
        user("Stop that and tell me the time.")
        delegate("del_1")
        assertTrue(fx.submitted.isEmpty())
        pass(VoiceLiveLoop.INTERRUPT_SETTLE_MS - 500)
        assertTrue(fx.submitted.isEmpty())
        pass(600)
        assertEquals(1, fx.submitted.size)
    }

    @Test fun aTurnAlreadyRunningWhenTheCallOpensIsNotReadOut() {
        up(turnRunning = true)
        loop.onTurnDelta("An old reply that started before the call. ")
        loop.onTurnEnded()
        assertTrue(fx.said().isEmpty())
        assertEquals(Phase.LISTENING, loop.phase)
    }

    @Test fun aTurnWithNothingToSayGetsAQuietNote() {
        up()
        user("Restart the printer.")
        delegate("del_1")
        loop.onTurnStarted()
        loop.onTurnDelta("```bash\nsystemctl restart cups\n```")
        loop.onTurnEnded()
        assertTrue(fx.said().isEmpty())
        assertEquals(listOf(VoiceLive.NO_RESULT), fx.thought())
    }

    @Test fun aDelegationNeverSeenRunningSettlesAfterTheGrace() {
        up()
        user("Do the thing.")
        delegate("del_1")
        pass(VoiceLiveLoop.SUBMIT_SETTLE_GRACE_MS + 1)
        assertNull(loop.delegation)
        assertEquals(listOf(VoiceLive.NO_RESULT), fx.thought())
    }

    @Test fun aFailedSubmitIsSaidAloud() {
        up()
        user("Send the invoice.")
        delegate("del_1")
        loop.onVoiceSubmitFailed()
        assertEquals(listOf(VoiceLive.COULD_NOT_REACH), fx.said())
        assertNull(loop.delegation)
    }

    @Test fun saying_stop_endsTheCall_butAStopRequestDoesNot() {
        up()
        user("stop the container")
        pass(VoiceLiveLoop.UTTERANCE_SETTLE_MS)
        assertNull(fx.ended)
        user("Stop.")
        pass(VoiceLiveLoop.UTTERANCE_SETTLE_MS - 100)
        assertNull(fx.ended)
        pass(200)
        assertEquals(EndReason.STOP_WORD, fx.ended)
        assertTrue(fx.log.contains("close"))
        assertEquals(Phase.ENDED, loop.phase)
    }

    @Test fun phasesFollowWhoIsTalking() {
        up()
        user("Hello there")
        assertEquals(Phase.CAPTURING, loop.phase)
        pass(VoiceLiveLoop.USER_TAIL_MS + 1)
        assertEquals(Phase.LISTENING, loop.phase)
        loop.onVoiceLevel(true)
        assertEquals(Phase.SPEAKING, loop.phase)
        loop.onVoiceLevel(false)
        assertEquals(Phase.LISTENING, loop.phase)
        voice("Hi!")
        assertEquals(Phase.SPEAKING, loop.phase)
    }

    @Test fun beforeTheSessionIsUpItShowsConnectingAndAFailureFallsBack() {
        loop.start(false)
        assertEquals(Phase.THINKING, loop.phase)
        assertFalse(loop.connected)
        loop.onStartFailed()
        assertEquals(EndReason.LIVE_UNAVAILABLE, fx.ended)
    }

    @Test fun aSessionThatDropsAfterItWasUpEndsTheCall() {
        up()
        loop.onTransportLost()
        assertEquals(EndReason.LIVE_DROPPED, fx.ended)
        // Nothing after the end does anything.
        loop.onEvent(LiveEvent.Delegation("late"))
        assertTrue(fx.submitted.isEmpty())
    }

    @Test fun theVendorClosingTheSessionEndsTheCall() {
        up()
        loop.onEvent(LiveEvent.Closed("idle_timeout", 60.0))
        assertEquals(EndReason.LIVE_DROPPED, fx.ended)
    }

    @Test fun muteTurnsTheMicOffAndTellsTheVoice() {
        up()
        loop.setMuted(true)
        assertTrue(loop.muted)
        assertEquals("mic:false", fx.log.last())
        assertEquals("session.input_audio.mute", fx.sent.last().getString("type"))
        user("words while muted")
        assertNotEquals(Phase.CAPTURING, loop.phase)
        loop.setMuted(false)
        assertEquals("mic:true", fx.log.last())
        assertEquals("session.input_audio.unmute", fx.sent.last().getString("type"))
    }

    @Test fun aPhoneCallHoldsTheCallAndItResumesAfter() {
        up()
        loop.onAudioFocusLost(permanent = false)
        assertEquals(Phase.HOLD, loop.phase)
        assertTrue(fx.log.containsAll(listOf("mic:false", "voice:false")))
        // An approval during the hold is said once the call resumes; delegations are ignored while held.
        loop.onApprovalWaiting("Ezra")
        assertTrue(fx.said().isEmpty())
        delegate("del_x")
        assertTrue(fx.submitted.isEmpty())
        loop.onAudioFocusGained()
        assertNotEquals(Phase.HOLD, loop.phase)
        assertTrue(fx.log.containsAll(listOf("mic:true", "voice:true")))
        assertEquals(listOf("Ezra needs your OK, check the screen."), fx.said())
        loop.onAudioFocusLost(permanent = true)
        assertEquals(EndReason.AUDIO_LOST, fx.ended)
    }

    @Test fun anApprovalIsPointedAtNeverAnswered() {
        up()
        loop.onApprovalWaiting("Ezra")
        assertEquals(listOf("Ezra needs your OK, check the screen."), fx.said())
        assertTrue(fx.submitted.isEmpty())
    }

    @Test fun hangUpClosesTheSession() {
        up()
        loop.hangUp()
        assertEquals(EndReason.HUNG_UP, fx.ended)
        assertEquals(listOf("close"), fx.log.filter { it == "close" })
        loop.hangUp()
        assertEquals(listOf("close"), fx.log.filter { it == "close" })
    }
}
