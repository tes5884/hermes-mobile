package com.nousresearch.hermesmobile.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** How a GPT-Live session ended, as far as the phone can tell (never the session id or any vendor detail). */
sealed class LiveCloseOutcome {
    /** No vendor session was made: hung up before the request went out, or the server refused the request. */
    object NoSession : LiveCloseOutcome() { override fun toString() = "NoSession" }
    /** The vendor's `session.closed` arrived: the session is over and its billing has stopped. */
    data class Confirmed(val reason: String, val usageSeconds: Double?) : LiveCloseOutcome()
    /** The end could not be confirmed ([why] is one of the `LiveSession.UNCONFIRMED_*` codes). */
    data class Unconfirmed(val why: String) : LiveCloseOutcome()
}

/**
 * One GPT-Live session's lifecycle, from the SDP offer to a confirmed close (pure: the WebRTC side is behind
 * [Transport], so the close rules are unit-tested with a dummy transport).
 *
 * The rules (Shomer, t_c6a25317):
 *  - Once the session request is out, the server may create a vendor session, so the request is never abandoned:
 *    a hang-up while it is in flight waits for its answer, connects that session with the mic and voice off just long
 *    enough to send `session.close`, and closes it like any other.
 *  - Closing sends `session.close`, checks that the data channel took it, and waits (bounded) for the vendor's
 *    terminal `session.closed`. Only that event counts as closed ([LiveCloseOutcome.Confirmed]); a refused send, a
 *    connection lost first, no answer in time or an unknown request outcome is [LiveCloseOutcome.Unconfirmed], which
 *    the app tells the owner about instead of claiming the session ended.
 *  - Only a refusal the server answered before or instead of creating a session ([refusedWithoutSession]) counts as
 *    [LiveCloseOutcome.NoSession]; a timeout or a lost connection on the request is unknown.
 *
 * [start] runs it on [scope], which must outlive the call (a hung-up call still closes its session); event methods
 * may be called from any thread.
 */
class LiveSession(
    private val transport: Transport,
    private val scope: CoroutineScope,
    private val listener: Listener,
    private val timing: Timing = Timing()
) {
    interface Transport {
        /** Opens the local peer and returns its SDP offer (nothing exists at the vendor yet). */
        suspend fun offer(): String
        /** Sends the offer to the dashboard, which creates the vendor session; returns the SDP answer. */
        suspend fun exchange(offer: String): String
        suspend fun applyAnswer(sdp: String)
        /** One event on the data channel; true only when the open channel took it. */
        suspend fun send(event: String): Boolean
        /** Mic and voice off: a session that comes up only to be closed must neither hear nor speak. */
        fun silence()
        /** Drops the peer connection and everything under it. Called once, last. */
        fun dispose()
    }

    interface Listener {
        /** The data channel is open: the call is up. */
        fun onUp()
        /** The session could not come up while the call still wanted it ([why]: a status or a kind, no detail). */
        fun onStartFailed(why: String)
        /** Exactly once, after the transport is disposed. */
        fun onFinished(outcome: LiveCloseOutcome)
    }

    data class Timing(
        val offerMs: Long = 15_000L,
        /** A call that is still wanted: how long the answered session may take to open its data channel. */
        val openMs: Long = 20_000L,
        /** A session being closed: how long it may take to open (and start) so `session.close` can be sent. */
        val drainOpenMs: Long = 10_000L,
        /** How long `session.closed` may take after `session.close` went out. */
        val closedMs: Long = 5_000L
    )

    companion object {
        const val UNCONFIRMED_REQUEST = "request_outcome_unknown"
        const val UNCONFIRMED_ANSWER = "answer_not_applied"
        const val UNCONFIRMED_NEVER_OPEN = "never_connected"
        const val UNCONFIRMED_NOT_SENT = "close_not_sent"
        const val UNCONFIRMED_NO_CLOSED = "no_session_closed"
        const val UNCONFIRMED_LOST = "connection_lost"
        const val UNCONFIRMED_CANCELLED = "cancelled"

        /**
         * Statuses after which the dashboard certainly made no vendor session (hermes_cli/web_routers/audio.py +
         * speech/voice/live.py): 4xx (bad request, auth, unknown profile; nothing ran), 503 (no key: before the vendor
         * call), 502 (the vendor answered with an error). A 500 or 504 can follow a vendor session that was made.
         */
        fun refusedWithoutSession(status: Int): Boolean = status in 400..499 || status == 502 || status == 503
    }

    private enum class Signal { OPEN, STARTED, CLOSED, LOST, HUNG_UP }

    private val hungUp = CompletableDeferred<Unit>()
    private val open = CompletableDeferred<Unit>()
    private val started = CompletableDeferred<Unit>()
    private val lost = CompletableDeferred<Unit>()
    private val closed = CompletableDeferred<LiveEvent.Closed>()
    private val finished = AtomicBoolean(false)

    /** True once the session request has gone out (from then on a vendor session may exist). */
    @Volatile var requested = false
        private set

    // ---------------------------------------------------------------- events (any thread)

    /** The `oai-events` data channel opened. */
    fun onChannelOpen() { open.complete(Unit) }
    /** `session.started`. */
    fun onStarted() { started.complete(Unit) }
    /** `session.closed`: the vendor's terminal event. */
    fun onClosed(event: LiveEvent.Closed) { closed.complete(event) }
    /** The transport is gone (data channel closed, peer failed). */
    fun onTransportLost() { lost.complete(Unit) }
    /** The call is over: close the session (whatever stage it is in). */
    fun close() { hungUp.complete(Unit) }

    // ---------------------------------------------------------------- lifecycle

    fun start(): Job = scope.launch {
        val outcome = try {
            run()
        } catch (e: CancellationException) {
            if (requested) LiveCloseOutcome.Unconfirmed(UNCONFIRMED_CANCELLED) else LiveCloseOutcome.NoSession
        }
        withContext(NonCancellable) { finish(outcome) }
    }

    private fun finish(outcome: LiveCloseOutcome) {
        if (!finished.compareAndSet(false, true)) return
        runCatching { transport.dispose() }
        listener.onFinished(outcome)
    }

    private suspend fun run(): LiveCloseOutcome {
        // 1. The offer: nothing exists at the vendor yet, so a hang-up here just stops.
        val offer = try {
            untilHungUp { withTimeout(timing.offerMs) { transport.offer() } } ?: return LiveCloseOutcome.NoSession
        } catch (e: TimeoutCancellationException) {
            return startFailed("timeout", LiveCloseOutcome.NoSession)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return startFailed(e.javaClass.simpleName, LiveCloseOutcome.NoSession)
        }
        if (hungUp.isCompleted) return LiveCloseOutcome.NoSession

        // 2. The request: from here the server may create a vendor session, so it is never abandoned.
        requested = true
        val answer = try {
            transport.exchange(offer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HermesHttpException) {
            return startFailed(e.status.toString(),
                if (refusedWithoutSession(e.status)) LiveCloseOutcome.NoSession else LiveCloseOutcome.Unconfirmed(UNCONFIRMED_REQUEST))
        } catch (e: Exception) {
            return startFailed(e.javaClass.simpleName, LiveCloseOutcome.Unconfirmed(UNCONFIRMED_REQUEST))
        }
        if (hungUp.isCompleted) transport.silence()
        try {
            transport.applyAnswer(answer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return startFailed("answer", LiveCloseOutcome.Unconfirmed(UNCONFIRMED_ANSWER))
        }

        // 3. Up: the call runs until it hangs up or the session ends by itself.
        if (!hungUp.isCompleted) {
            when (withTimeoutOrNull(timing.openMs) { next(Signal.OPEN, Signal.CLOSED, Signal.LOST, Signal.HUNG_UP) }) {
                Signal.OPEN -> {
                    listener.onUp()
                    when (next(Signal.CLOSED, Signal.LOST, Signal.HUNG_UP)) {
                        Signal.CLOSED -> return confirmed()
                        Signal.LOST -> return LiveCloseOutcome.Unconfirmed(UNCONFIRMED_LOST)
                        else -> Unit
                    }
                }
                Signal.CLOSED -> return startFailed("closed", confirmed())
                Signal.LOST -> listener.onStartFailed("lost")
                Signal.HUNG_UP -> Unit
                else -> listener.onStartFailed("timeout") // no channel in time; it may still open below
            }
        }

        // 4. Close.
        return closeSession()
    }

    private suspend fun closeSession(): LiveCloseOutcome {
        // The call is over for the user: nothing more is heard or said while the session closes.
        transport.silence()
        if (closed.isCompleted) return confirmed()
        if (lost.isCompleted) return LiveCloseOutcome.Unconfirmed(if (open.isCompleted) UNCONFIRMED_LOST else UNCONFIRMED_NEVER_OPEN)
        if (!open.isCompleted || !started.isCompleted) {
            // A session that is coming up only to be closed: give it a moment to open (and start, as the vendor wants
            // before commands), so session.close can reach it.
            val firstWait = withTimeoutOrNull(timing.drainOpenMs) {
                if (!open.isCompleted) {
                    val s = next(Signal.OPEN, Signal.CLOSED, Signal.LOST)
                    if (s != Signal.OPEN) return@withTimeoutOrNull s
                }
                next(Signal.STARTED, Signal.CLOSED, Signal.LOST)
            }
            when (firstWait) {
                Signal.CLOSED -> return confirmed()
                Signal.LOST -> return LiveCloseOutcome.Unconfirmed(if (open.isCompleted) UNCONFIRMED_LOST else UNCONFIRMED_NEVER_OPEN)
                else -> if (!open.isCompleted) return LiveCloseOutcome.Unconfirmed(UNCONFIRMED_NEVER_OPEN)
            }
        }
        val sent = try { transport.send(VoiceLive.close()) } catch (e: CancellationException) { throw e } catch (e: Exception) { false }
        if (!sent) return if (closed.isCompleted) confirmed() else LiveCloseOutcome.Unconfirmed(UNCONFIRMED_NOT_SENT)
        return when (withTimeoutOrNull(timing.closedMs) { next(Signal.CLOSED, Signal.LOST) }) {
            Signal.CLOSED -> confirmed()
            Signal.LOST -> LiveCloseOutcome.Unconfirmed(UNCONFIRMED_LOST)
            else -> LiveCloseOutcome.Unconfirmed(UNCONFIRMED_NO_CLOSED)
        }
    }

    private fun startFailed(why: String, outcome: LiveCloseOutcome): LiveCloseOutcome {
        if (!hungUp.isCompleted) listener.onStartFailed(why)
        return outcome
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun confirmed(): LiveCloseOutcome {
        val e = closed.getCompleted()
        return LiveCloseOutcome.Confirmed(e.reason, e.usageSeconds)
    }

    /** The first of [signals] to happen (an earlier one in the list wins when several already have). */
    private suspend fun next(vararg signals: Signal): Signal = select {
        for (s in signals) when (s) {
            Signal.CLOSED -> closed.onAwait { Signal.CLOSED }
            Signal.OPEN -> open.onAwait { Signal.OPEN }
            Signal.STARTED -> started.onAwait { Signal.STARTED }
            Signal.LOST -> lost.onAwait { Signal.LOST }
            Signal.HUNG_UP -> hungUp.onAwait { Signal.HUNG_UP }
        }
    }

    /** Runs [block], or returns null as soon as the call hangs up (the block is cancelled). */
    private suspend fun <T> untilHungUp(block: suspend () -> T): T? = coroutineScope {
        val work = async { block() }
        val watch = launch { hungUp.await(); work.cancel() }
        try {
            work.await()
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException && hungUp.isCompleted) null else throw e
        } finally {
            watch.cancel()
        }
    }
}
