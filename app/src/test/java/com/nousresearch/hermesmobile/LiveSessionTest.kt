package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.HermesHttpException
import com.nousresearch.hermesmobile.data.LiveCloseOutcome
import com.nousresearch.hermesmobile.data.LiveEvent
import com.nousresearch.hermesmobile.data.LiveSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.Collections

/**
 * The GPT-Live session lifecycle against a dummy local transport (no WebRTC, no network, no vendor, no speech):
 * Shomer t_c6a25317 — a hang-up while the session request is in flight, a refused close send, and the terminal
 * `session.closed`.
 */
class LiveSessionTest {
    private val fast = LiveSession.Timing(offerMs = 1_000, openMs = 300, drainOpenMs = 300, closedMs = 300)

    /** A stand-in for the WebRTC peer + the dashboard's session route; the test plays the vendor. */
    private class DummyTransport : LiveSession.Transport {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var offerDelayMs = 0L
        val request = CompletableDeferred<String>()
        var sendAccepted = true
        var onSend: (String) -> Unit = {}

        override suspend fun offer(): String { log += "offer"; delay(offerDelayMs); return "v=0 offer\r\n" }
        override suspend fun exchange(offer: String): String { log += "request"; return request.await() }
        override suspend fun applyAnswer(sdp: String) { log += "answer" }
        override suspend fun send(event: String): Boolean {
            log += "send:" + JSONObject(event).getString("type")
            onSend(event)
            return sendAccepted
        }
        override fun silence() { log += "silence" }
        override fun dispose() { log += "dispose" }
    }

    private class Recorder : LiveSession.Listener {
        val ups = mutableListOf<Unit>()
        val startFailures = mutableListOf<String>()
        val outcomes = mutableListOf<LiveCloseOutcome>()
        val finished = CompletableDeferred<LiveCloseOutcome>()
        override fun onUp() { ups += Unit }
        override fun onStartFailed(why: String) { startFailures += why }
        override fun onFinished(outcome: LiveCloseOutcome) { outcomes += outcome; finished.complete(outcome) }
    }

    private fun CoroutineScope.session(t: DummyTransport, r: Recorder) = LiveSession(t, this, r, fast)

    private suspend fun until(what: String, cond: () -> Boolean) {
        try { withTimeout(2_000) { while (!cond()) delay(5) } } catch (e: Exception) { throw AssertionError("never: $what") }
    }

    private suspend fun upAndRunning(s: LiveSession, t: DummyTransport, r: Recorder) {
        until("request sent") { "request" in t.log }
        t.request.complete("v=0 answer\r\n")
        until("answer applied") { "answer" in t.log }
        s.onChannelOpen()
        s.onStarted()
        until("call up") { r.ups.isNotEmpty() }
    }

    // ---------------------------------------------------------------- hang-up while the session request is in flight

    @Test fun aHangUpDuringTheRequestStillConnectsAndClosesTheSessionTheServerMade() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        t.onSend = { if (JSONObject(it).getString("type") == "session.close") s.onClosed(LiveEvent.Closed("close_requested", 4.0)) }
        s.start()
        until("request sent") { "request" in t.log }
        s.close()                        // the user hangs up while the POST is out...
        delay(100)
        assertTrue("the request is not abandoned", r.outcomes.isEmpty())
        t.request.complete("v=0 answer\r\n") // ...and the server's (delayed) answer arrives afterwards
        until("answer applied") { "answer" in t.log }
        s.onChannelOpen(); s.onStarted()
        assertEquals(LiveCloseOutcome.Confirmed("close_requested", 4.0), r.finished.await())
        val log = t.log.toList()
        assertTrue("silenced before it connects: $log", log.indexOf("silence") in 0 until log.indexOf("answer"))
        assertTrue(log.indexOf("answer") < log.indexOf("send:session.close"))
        assertEquals("dispose", log.last())
        assertTrue("never reported as a live call", r.ups.isEmpty())
        assertTrue("a hung-up call does not fall back", r.startFailures.isEmpty())
    }

    @Test fun aHangUpDuringARequestThatTimesOutIsUnconfirmedNotEnded() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        s.start()
        until("request sent") { "request" in t.log }
        s.close()
        t.request.completeExceptionally(IOException("timeout")) // the server may still have made a session
        assertEquals(LiveCloseOutcome.Unconfirmed(LiveSession.UNCONFIRMED_REQUEST), r.finished.await())
        assertEquals("dispose", t.log.last())
        assertTrue(r.startFailures.isEmpty())
    }

    @Test fun aHangUpDuringARequestTheServerRefusedLeavesNoSession() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        s.start()
        until("request sent") { "request" in t.log }
        s.close()
        t.request.completeExceptionally(HermesHttpException(503, "no key"))
        assertEquals(LiveCloseOutcome.NoSession, r.finished.await())
        assertFalse(t.log.any { it.startsWith("send:") })
    }

    @Test fun anAnsweredSessionThatNeverOpensAfterTheHangUpIsUnconfirmed() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        s.start()
        until("request sent") { "request" in t.log }
        s.close()
        t.request.complete("v=0 answer\r\n")
        assertEquals(LiveCloseOutcome.Unconfirmed(LiveSession.UNCONFIRMED_NEVER_OPEN), r.finished.await())
        assertFalse("nothing to send on a channel that never opened", t.log.any { it.startsWith("send:") })
        assertEquals("dispose", t.log.last())
    }

    @Test fun aHangUpBeforeTheRequestGoesOutMakesNoSession() = runBlocking {
        val t = DummyTransport().apply { offerDelayMs = 500 }; val r = Recorder(); val s = session(t, r)
        s.start()
        until("offer started") { "offer" in t.log }
        s.close()
        assertEquals(LiveCloseOutcome.NoSession, r.finished.await())
        assertFalse("the request never goes out", "request" in t.log)
        assertFalse(s.requested)
    }

    // ---------------------------------------------------------------- starting

    @Test fun onlyARefusalTheServerAnsweredCountsAsNoSession() {
        for (status in listOf(400, 401, 403, 404, 422, 502, 503)) assertTrue("$status", LiveSession.refusedWithoutSession(status))
        for (status in listOf(500, 504, 200)) assertFalse("$status", LiveSession.refusedWithoutSession(status))
    }

    @Test fun aRefusedRequestFallsBackWithNoSessionAndAnUnknownOneIsUnconfirmed() = runBlocking {
        val t1 = DummyTransport(); val r1 = Recorder(); val s1 = session(t1, r1)
        s1.start()
        until("request sent") { "request" in t1.log }
        t1.request.completeExceptionally(HermesHttpException(502, "vendor refused"))
        assertEquals(LiveCloseOutcome.NoSession, r1.finished.await())
        assertEquals(listOf("502"), r1.startFailures)

        val t2 = DummyTransport(); val r2 = Recorder(); val s2 = session(t2, r2)
        s2.start()
        until("request sent") { "request" in t2.log }
        t2.request.completeExceptionally(HermesHttpException(500, "boom"))
        assertEquals(LiveCloseOutcome.Unconfirmed(LiveSession.UNCONFIRMED_REQUEST), r2.finished.await())
        assertEquals(listOf("500"), r2.startFailures)
    }

    @Test fun aSessionThatNeverOpensFallsBackAndIsUnconfirmed() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        s.start()
        until("request sent") { "request" in t.log }
        t.request.complete("v=0 answer\r\n")
        until("fell back") { r.startFailures.isNotEmpty() }
        assertEquals(listOf("timeout"), r.startFailures)
        s.close() // the call falls back to chained, which ends this engine
        assertEquals(LiveCloseOutcome.Unconfirmed(LiveSession.UNCONFIRMED_NEVER_OPEN), r.finished.await())
    }

    // ---------------------------------------------------------------- closing a running session

    @Test fun theTerminalSessionClosedConfirmsTheClose() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        t.onSend = { if (JSONObject(it).getString("type") == "session.close") s.onClosed(LiveEvent.Closed("close_requested", 61.0)) }
        s.start()
        upAndRunning(s, t, r)
        s.close()
        assertEquals(LiveCloseOutcome.Confirmed("close_requested", 61.0), r.finished.await())
        val log = t.log.toList()
        assertTrue("mic and voice off while it closes", log.indexOf("silence") < log.indexOf("send:session.close"))
        assertEquals(listOf("send:session.close", "dispose"), log.takeLast(2))
        assertEquals(1, r.ups.size)
    }

    @Test fun aRefusedCloseSendIsUnconfirmedNotEnded() = runBlocking {
        val t = DummyTransport().apply { sendAccepted = false }; val r = Recorder(); val s = session(t, r)
        s.start()
        upAndRunning(s, t, r)
        s.close()
        assertEquals(LiveCloseOutcome.Unconfirmed(LiveSession.UNCONFIRMED_NOT_SENT), r.finished.await())
        assertEquals("dispose", t.log.last())
    }

    @Test fun aSentCloseWithNoSessionClosedInTimeIsUnconfirmed() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        s.start()
        upAndRunning(s, t, r)
        val before = System.nanoTime()
        s.close()
        assertEquals(LiveCloseOutcome.Unconfirmed(LiveSession.UNCONFIRMED_NO_CLOSED), r.finished.await())
        assertTrue("it waited for the terminal event", (System.nanoTime() - before) / 1_000_000 >= fast.closedMs)
    }

    @Test fun aConnectionLostBeforeSessionClosedIsUnconfirmed() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        t.onSend = { s.onTransportLost() }
        s.start()
        upAndRunning(s, t, r)
        s.close()
        assertEquals(LiveCloseOutcome.Unconfirmed(LiveSession.UNCONFIRMED_LOST), r.finished.await())
    }

    @Test fun aSessionTheVendorEndsByItselfIsConfirmedWithoutAClose() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        s.start()
        upAndRunning(s, t, r)
        s.onClosed(LiveEvent.Closed("expired", 3600.0))
        assertEquals(LiveCloseOutcome.Confirmed("expired", 3600.0), r.finished.await())
        assertFalse(t.log.any { it.startsWith("send:") })
        s.close() // the call's own end afterwards changes nothing
        delay(50)
        assertEquals(1, r.outcomes.size)
        assertEquals(1, t.log.count { it == "dispose" })
    }

    @Test fun aCloseBeforeSessionStartedWaitsForItThenSends() = runBlocking {
        val t = DummyTransport(); val r = Recorder(); val s = session(t, r)
        t.onSend = { s.onClosed(LiveEvent.Closed("close_requested", null)) }
        s.start()
        until("request sent") { "request" in t.log }
        t.request.complete("v=0 answer\r\n")
        until("answer applied") { "answer" in t.log }
        s.onChannelOpen()
        until("call up") { r.ups.isNotEmpty() }
        s.close()
        delay(100)
        assertFalse("waits for session.started first", t.log.any { it.startsWith("send:") })
        s.onStarted()
        assertEquals(LiveCloseOutcome.Confirmed("close_requested", null), r.finished.await())
    }

    // ---------------------------------------------------------------- wiring

    @Test fun theEngineAndTheAppUseTheSessionLifecycle() {
        val engine = File("src/main/java/com/nousresearch/hermesmobile/features/VoiceLiveEngine.kt").readText()
        // Closing goes through LiveSession, never a fire-and-forget send + sleep.
        assertTrue(engine.contains("session.close()"))
        assertFalse(engine.contains("Thread.sleep"))
        // The send reports DataChannel.send's own answer.
        assertTrue(engine.contains("channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) ?: false"))
        // session.started / session.closed reach the lifecycle before the call's running check (it may be closing).
        val events = engine.substring(engine.indexOf("private fun onLiveEvent"))
        assertTrue(events.indexOf("session.onClosed(event)") in 0 until events.indexOf("if (!running) return@post"))
        assertTrue(events.indexOf("session.onStarted()") in 0 until events.indexOf("if (!running) return@post"))
        // Its own scope, so a hung-up call still finishes closing.
        assertTrue(engine.contains("CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)"))
        val lifecycle = File("src/main/java/com/nousresearch/hermesmobile/data/LiveSession.kt").readText()
        assertTrue(lifecycle.contains("transport.send(VoiceLive.close())"))
        // The app says so when a close is not confirmed.
        val vm = File("src/main/java/com/nousresearch/hermesmobile/HermesViewModel.kt").readText()
        assertTrue(vm.contains("override fun liveSessionFinished(outcome: com.nousresearch.hermesmobile.data.LiveCloseOutcome) = this@HermesViewModel.liveSessionFinished(outcome)"))
        assertTrue(vm.contains("snackbar = string(R.string.call_live_close_unconfirmed)"))
    }
}
