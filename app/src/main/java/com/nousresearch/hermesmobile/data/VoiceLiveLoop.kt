package com.nousresearch.hermesmobile.data

import com.nousresearch.hermesmobile.data.VoiceCallLoop.EndReason
import com.nousresearch.hermesmobile.data.VoiceCallLoop.Phase

/**
 * A GPT-Live call's conversation, as a pure state machine (main thread, unit-tested). It follows the desktop's
 * `use-voice-live-conversation.ts`:
 *  - the voice model owns the mic and the speaker and handles barge-in itself (server VAD): talking over it stops it;
 *  - each delegation becomes a Hermes turn in the bot's chat: the user's last words + the recent spoken exchange;
 *    a delegation while a turn still runs stops that turn, and is sent once it settles (or after a short wait);
 *  - the reply streams back as commentary, sentence by sentence; a turn with nothing to say gets a quiet note;
 *  - "stop" (the whole settled utterance) ends the call; an approval is pointed at, answered by tap only;
 *  - a phone call holds it (mic and voice off), and it picks up again after.
 * Phases reuse [VoiceCallLoop.Phase], so the call screen is the same for both engines (no TRANSCRIBING here).
 * The engine owns WebRTC, implements [Effects] and feeds events back.
 */
class VoiceLiveLoop(private val fx: Effects, private val now: () -> Long = System::currentTimeMillis) : CallTurns {
    interface Effects {
        /** One client event (JSON text) on the data channel; false when it could not be sent. */
        fun send(event: String): Boolean
        /** The microphone track on/off (mute, hold). */
        fun setMicEnabled(enabled: Boolean)
        /** The voice's audio on/off (hold). */
        fun setVoiceAudible(audible: Boolean)
        /** Stop the bot's running turn (the chat's Stop). */
        fun interruptTurn()
        /** Send [prompt] as the user's turn in the bot chat, with the spoken exchange as voice_context. */
        fun submit(prompt: String, voiceContext: String)
        fun phaseChanged(phase: Phase)
        /** Close the live session (session.close, then the transport). */
        fun closeSession()
        fun ended(reason: EndReason)
    }

    companion object {
        /** How long a delegation waits for the turn it interrupted to settle before it is sent anyway. */
        const val INTERRUPT_SETTLE_MS = 5_000L
        /** How long a sent delegation may wait to be seen running before "idle and no reply" counts as finished. */
        const val SUBMIT_SETTLE_GRACE_MS = 15_000L
        /** Quiet after the user's last words before the utterance is judged whole ("stop" vs "stop the container"). */
        const val UTTERANCE_SETTLE_MS = 1_500L
        /** The voice counts as speaking this long after its last transcript word (when the level probe says nothing). */
        const val VOICE_TAIL_MS = 800L
        /** The user counts as talking this long after their last transcript word. */
        const val USER_TAIL_MS = 1_200L
        private const val TRANSCRIPT_MAX = 2_000
        private const val TRANSCRIPT_KEEP = 1_500
    }

    private data class Held(val id: String, val prompt: String, val context: String, val deadline: Long)

    var phase = Phase.THINKING
        private set
    var muted = false
        private set
    var connected = false
        private set
    var turnRunning = false
        private set
    /** The delegation Hermes is answering now (null: none in flight). */
    var delegation: String? = null
        private set

    private var ended = false
    private var hold = false
    private val transcript = ArrayList<LiveFragment>()
    private val utterance = StringBuilder()
    private var lastUserAt = Long.MIN_VALUE / 2
    private var lastVoiceAt = Long.MIN_VALUE / 2
    private var voiceLevel = false
    private var held: Held? = null
    private var turnObserved = false
    private var submittedAt = 0L
    private val sentences = SpeechSentences()
    private val unsent = StringBuilder()
    private var spokeAny = false
    private var events = 0L
    private var unannounced: String? = null

    private fun eventId(prefix: String) = "${prefix}_${++events}"

    private val live get() = !ended

    // ---------------------------------------------------------------- lifecycle

    /** The call opens (the session is still connecting). A turn already running is not this call's to speak. */
    fun start(turnAlreadyRunning: Boolean) {
        turnRunning = turnAlreadyRunning
        phase = Phase.THINKING
        fx.phaseChanged(phase)
    }

    /** `session.started`: the voice is up and listening. */
    fun onConnected() {
        if (!live || connected) return
        connected = true
        if (muted) fx.send(VoiceLive.mute(true, eventId("mute")))
        refresh()
    }

    fun onEvent(event: LiveEvent) {
        if (!live) return
        when (event) {
            is LiveEvent.Started -> onConnected()
            is LiveEvent.Transcript -> onTranscript(event.fragment)
            is LiveEvent.Delegation -> onDelegation(event.id)
            is LiveEvent.Error -> Unit // logged by the engine; the session goes on (a fatal one closes it)
            is LiveEvent.Closed -> end(if (connected) EndReason.LIVE_DROPPED else EndReason.LIVE_UNAVAILABLE)
        }
    }

    /** The transport is gone without a `session.closed` (ICE failed, data channel closed). */
    fun onTransportLost() = end(if (connected) EndReason.LIVE_DROPPED else EndReason.LIVE_UNAVAILABLE)

    /** The session could not be set up (no key, vendor refused, no answer, mic failure before it was up). */
    fun onStartFailed() = end(EndReason.LIVE_UNAVAILABLE)

    fun hangUp() = end(EndReason.HUNG_UP)
    fun chatClosed() = end(EndReason.CHAT_CLOSED)
    fun fail() = end(EndReason.FAILED)

    private fun end(reason: EndReason) {
        if (!live) return
        ended = true
        delegation = null
        held = null
        phase = Phase.ENDED
        fx.phaseChanged(Phase.ENDED)
        fx.closeSession()
        fx.ended(reason)
    }

    // ---------------------------------------------------------------- what the voice hears and says

    private fun onTranscript(f: LiveFragment) {
        transcript += f
        if (transcript.size > TRANSCRIPT_MAX) transcript.subList(0, transcript.size - TRANSCRIPT_KEEP).clear()
        if (f.user) {
            utterance.append(f.text)
            lastUserAt = now()
        } else lastVoiceAt = now()
        refresh()
    }

    /** The level probe on the voice's audio track: it is audible / quiet. */
    fun onVoiceLevel(speaking: Boolean) {
        if (!live || voiceLevel == speaking) return
        voiceLevel = speaking
        refresh()
    }

    private fun onDelegation(id: String) {
        if (hold) return
        val (prompt, context) = VoiceLive.delegationPrompt(VoiceLive.contextWindow(transcript))
        // The voice never delegates a bare "stop" itself, but a stop phrase that reaches here still ends the call.
        if (prompt.isNotBlank() && VoiceStop.isStop(prompt)) { end(EndReason.STOP_WORD); return }
        if (prompt.isBlank()) return
        newReply(id)
        if (turnRunning) {
            // A newer request supersedes the running turn: stop it, so what the voice says answers the last ask.
            fx.interruptTurn()
            held = Held(id, prompt, context, now() + INTERRUPT_SETTLE_MS)
        } else send(prompt, context)
        refresh()
    }

    private fun newReply(id: String) {
        delegation = id
        sentences.reset()
        unsent.setLength(0)
        spokeAny = false
        turnObserved = false
    }

    private fun send(prompt: String, context: String) {
        held = null
        submittedAt = now()
        turnObserved = false
        fx.submit(prompt, context)
    }

    /** Whether the running turn's words are the current delegation's reply. */
    private val speakingFor get() = delegation?.takeIf { held == null && turnObserved }

    override fun onTurnStarted() {
        if (!live) return
        val wasRunning = turnRunning
        turnRunning = true
        // Only the turn our delegation started is spoken; one that was already running (or started elsewhere) is not.
        if (!wasRunning && delegation != null && held == null) turnObserved = true
        refresh()
    }

    override fun onTurnDelta(text: String) {
        if (!live || speakingFor == null) return
        sentences.feed(text).forEach { unsent.append(it).append(' ') }
    }

    override fun onTurnEnded() {
        if (!live) return
        turnRunning = false
        val waiting = held
        if (waiting != null) {
            // The interrupted turn settled: the request it was holding goes now.
            send(waiting.prompt, waiting.context)
            refresh()
            return
        }
        val id = speakingFor
        if (id != null) {
            sentences.flush().forEach { unsent.append(it).append(' ') }
            flush(id)
            if (!spokeAny) fx.send(VoiceLive.thinking(id, VoiceLive.NO_RESULT, eventId("think")))
            delegation = null
        }
        refresh()
    }

    override fun onVoiceSubmitFailed() {
        if (!live) return
        val id = delegation ?: return
        speak(id, VoiceLive.COULD_NOT_REACH)
        delegation = null
        held = null
        refresh()
    }

    override fun onApprovalWaiting(botName: String) {
        if (!live) return
        if (hold || !connected) { unannounced = botName; return }
        speak(delegation, VoiceSpeech.approvalLine(botName))
    }

    private fun flush(id: String) {
        if (unsent.isBlank()) { unsent.setLength(0); return }
        speak(id, unsent.toString())
        unsent.setLength(0)
    }

    private fun speak(id: String?, text: String) {
        for (chunk in VoiceLive.chunkForCommentary(text)) {
            if (fx.send(VoiceLive.commentary(id, chunk, eventId("say")))) spokeAny = true
        }
    }

    /** Every ~250 ms: streams finished sentences, sends a held request, settles a silent turn, judges "stop". */
    fun onTick() {
        if (!live) return
        val t = now()
        held?.let { if (t >= it.deadline) send(it.prompt, it.context) }
        speakingFor?.let { flush(it) }
        val id = delegation
        if (id != null && held == null && !turnObserved && !turnRunning && t - submittedAt > SUBMIT_SETTLE_GRACE_MS) {
            // Never seen running (refused quietly, or answered before the call saw it start): don't wait forever.
            fx.send(VoiceLive.thinking(id, VoiceLive.NO_RESULT, eventId("think")))
            delegation = null
        }
        if (utterance.isNotEmpty() && t - lastUserAt >= UTTERANCE_SETTLE_MS) {
            val said = utterance.toString()
            utterance.setLength(0)
            if (VoiceStop.isStop(said)) { end(EndReason.STOP_WORD); return }
        }
        unannounced?.takeIf { connected && !hold }?.let { unannounced = null; speak(delegation, VoiceSpeech.approvalLine(it)) }
        refresh()
    }

    // ---------------------------------------------------------------- mute, hold

    fun setMuted(mute: Boolean) {
        if (!live || muted == mute) return
        muted = mute
        if (!hold) {
            fx.setMicEnabled(!mute)
            if (connected) fx.send(VoiceLive.mute(mute, eventId(if (mute) "mute" else "unmute")))
        }
        refresh()
    }

    /** Another app took the audio (a phone call ringing): hold; [permanent] = it is not coming back. */
    fun onAudioFocusLost(permanent: Boolean) {
        if (!live) return
        if (permanent) { end(EndReason.AUDIO_LOST); return }
        if (hold) return
        hold = true
        fx.setMicEnabled(false)
        fx.setVoiceAudible(false)
        if (connected && !muted) fx.send(VoiceLive.mute(true, eventId("mute")))
        refresh()
    }

    fun onAudioFocusGained() {
        if (!live || !hold) return
        hold = false
        fx.setVoiceAudible(true)
        if (!muted) {
            fx.setMicEnabled(true)
            if (connected) fx.send(VoiceLive.mute(false, eventId("unmute")))
        }
        unannounced?.takeIf { connected }?.let { unannounced = null; speak(delegation, VoiceSpeech.approvalLine(it)) }
        refresh()
    }

    // ---------------------------------------------------------------- phase

    private fun refresh() {
        if (!live) return
        val t = now()
        val next = when {
            hold -> Phase.HOLD
            !connected -> Phase.THINKING
            voiceLevel || t - lastVoiceAt < VOICE_TAIL_MS -> Phase.SPEAKING
            !muted && t - lastUserAt < USER_TAIL_MS -> Phase.CAPTURING
            delegation != null -> Phase.THINKING
            else -> Phase.LISTENING
        }
        if (next != phase) {
            phase = next
            fx.phaseChanged(next)
        }
    }
}
