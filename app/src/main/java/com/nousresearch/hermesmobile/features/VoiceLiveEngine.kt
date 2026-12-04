package com.nousresearch.hermesmobile.features

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.nousresearch.hermesmobile.R
import com.nousresearch.hermesmobile.data.CallEngine
import com.nousresearch.hermesmobile.data.CallRouteKind
import com.nousresearch.hermesmobile.data.CallTurns
import com.nousresearch.hermesmobile.data.HermesRestClient
import com.nousresearch.hermesmobile.data.LiveCloseOutcome
import com.nousresearch.hermesmobile.data.LiveEvent
import com.nousresearch.hermesmobile.data.LiveSession
import com.nousresearch.hermesmobile.data.VoiceCallLoop
import com.nousresearch.hermesmobile.data.VoiceCallUi
import com.nousresearch.hermesmobile.data.VoiceLive
import com.nousresearch.hermesmobile.data.VoiceLiveLoop
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A GPT-Live call with one bot (Hermes `voice.voice_chat_mode: gpt-live`): one WebRTC session with OpenAI's live
 * voice model, which listens and speaks at the same time (barge-in is the vendor's own voice activity detection) and
 * delegates every real request to Hermes as a turn in the bot's chat ([VoiceLiveLoop]).
 *
 * Security: the phone never sees the OpenAI key. It sends its SDP offer to the dashboard's
 * `POST /api/audio/voice-live/session?profile=` (the same signed-in gateway connection as every other call request),
 * which creates the session with the key server-side and answers with the SDP answer and a session id. Neither the
 * SDP nor the session id is logged or kept beyond this object. Ending the call closes the vendor session through
 * [LiveSession]: `session.close`, then the vendor's `session.closed` before the peer connection is torn down; a
 * request still in flight is waited for and its session closed too. A close that can't be confirmed is reported to
 * the app ([Host.liveSessionFinished]) instead of being taken as ended.
 *
 * Audio: WebRTC's own device module (VOICE_COMMUNICATION mic with the platform echo canceller and noise suppressor,
 * voice-call playback) under [CallAudio]'s focus and routing (earpiece, speaker, wired, Bluetooth), kept alive with
 * the screen off by [VoiceCallService]. All WebRTC calls run on one thread ([rtc]); [loop] runs on the main thread.
 */
class VoiceLiveEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val rest: HermesRestClient,
    private val profile: String,
    botLabel: String,
    /** The chat's recent text turns, to seed the live voice ([VoiceLive.toLiveHistory]). */
    private val history: JSONArray,
    private val host: Host
) : VoiceLiveLoop.Effects, CallEngine {
    interface Host {
        fun submitLiveTurn(prompt: String, voiceContext: String)
        fun interruptVoiceTurn()
        fun voiceCallChanged(ui: VoiceCallUi)
        fun voiceCallEnded(reason: VoiceCallLoop.EndReason)
        /** The vendor session's end, once known (may come seconds after [voiceCallEnded]); main thread. */
        fun liveSessionFinished(outcome: LiveCloseOutcome)
    }

    companion object {
        private const val TAG = "HermesCall"
        private const val ICE_GATHER_TIMEOUT_MS = 10_000L
        private const val SESSION_TIMEOUT_S = 45L
        private const val DISCONNECT_GRACE_MS = 5_000L
        private const val LEVEL_SPEAKING = 0.02
        @Volatile private var initialized = false

        private fun initialize(context: Context) {
            if (initialized) return
            synchronized(this) {
                if (initialized) return
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
                initialized = true
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    val loop = VoiceLiveLoop(this)
    override val turns: CallTurns get() = loop
    private var ui = VoiceCallUi(profile = profile, label = botLabel)
    /** Main thread. */
    private var running = false
    private var tickJob: Job? = null
    private var probeJob: Job? = null

    /**
     * The vendor session's lifecycle. Its own scope, not the view model's: a hung-up call (or a cleared view model)
     * still finishes closing the session it asked for; the scope ends with it.
     */
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val session = LiveSession(Transport(), sessionScope, object : LiveSession.Listener {
        override fun onUp() { if (running) loop.onConnected() }
        override fun onStartFailed(why: String) = startFailed(why)
        override fun onFinished(outcome: LiveCloseOutcome) {
            // The outcome kind and the vendor's reason/usage only: never the session id.
            when (outcome) {
                is LiveCloseOutcome.Unconfirmed -> android.util.Log.w(TAG, "live close not confirmed: ${outcome.why}")
                is LiveCloseOutcome.Confirmed -> android.util.Log.i(TAG, "live closed: ${outcome.reason}, ${outcome.usageSeconds ?: "?"} s")
                LiveCloseOutcome.NoSession -> Unit
            }
            host.liveSessionFinished(outcome)
            sessionScope.cancel()
        }
    })

    private val audio = CallAudio(context, object : CallAudio.Listener {
        override fun onFocusLost(permanent: Boolean) { loop.onAudioFocusLost(permanent); if (!permanent) publish() }
        override fun onFocusGained() { loop.onAudioFocusGained(); publish() }
        override fun onRoutesChanged() { if (running) publish() }
    })

    // ---------------------------------------------------------------- WebRTC state (rtc thread only)

    private val rtcExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "hermes-live-rtc") }
    private val rtc = rtcExecutor.asCoroutineDispatcher()
    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var micSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var disposed = false
    private val iceGathered = CompletableDeferred<Unit>()
    @Volatile private var channelOpen = false
    @Volatile private var micEnabled = true
    @Volatile private var voiceAudible = true

    /** Runs [block] on the rtc thread unless the engine is torn down. */
    private fun onRtc(block: () -> Unit) {
        try { rtcExecutor.execute { if (!disposed) runCatching(block).onFailure { android.util.Log.w(TAG, "live rtc: ${it.javaClass.simpleName}") } } }
        catch (_: RejectedExecutionException) { }
    }

    // ---------------------------------------------------------------- lifecycle (main thread)

    /** Starts the call. Returns false (nothing started) when the audio can't be had (e.g. a phone call is on). */
    fun start(turnRunning: Boolean): Boolean {
        if (!audio.start()) return false
        running = true
        loop.start(turnRunning)
        publish(notice = context.getString(R.string.call_live_connecting))
        tickJob = scope.launch { while (isActive && running) { delay(250); loop.onTick() } }
        session.start()
        return true
    }

    override fun hangUp() = loop.hangUp()
    override fun chatClosed() = loop.chatClosed()
    override fun setMuted(muted: Boolean) { loop.setMuted(muted); publish() }
    override fun selectRoute(kind: CallRouteKind) { audio.select(kind); publish() }

    /** The WebRTC side of [LiveSession]: offer and answer on the rtc thread, the request over the signed-in REST client. */
    private inner class Transport : LiveSession.Transport {
        override suspend fun offer(): String = withContext(rtc) { openPeer() }

        override suspend fun exchange(offer: String): String {
            // Byte-exact offer (the vendor's parser needs its trailing CRLF); the key stays on the server.
            val body = JSONObject().put("sdp", offer)
            if (history.length() > 0) body.put("history", history)
            val reply = rest.scopedApi(profile, "/api/audio/voice-live/session", "POST", body, SESSION_TIMEOUT_S)
            val sdp = reply.optJSONObject("transport")?.optString("sdp").orEmpty()
            check(reply.optBoolean("ok") && sdp.isNotBlank()) { "no session answer" }
            return sdp
        }

        override suspend fun applyAnswer(sdp: String) = withContext(rtc) { setRemote(sdp) }

        override suspend fun send(event: String): Boolean {
            if (rtcExecutor.isShutdown) return false
            val bytes = event.toByteArray(Charsets.UTF_8)
            // DataChannel.send's own answer: false when the channel is not open or its buffer refused the message.
            return withContext(rtc) { !disposed && channelOpen && (channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) ?: false) }
        }

        override fun silence() {
            micEnabled = false
            voiceAudible = false
            onRtc { micTrack?.setEnabled(false); adm?.setMicrophoneMute(true); adm?.setSpeakerMute(true) }
        }

        override fun dispose() = onRtc { teardown() }
    }

    private fun startFailed(why: String) {
        if (!running || loop.connected) return
        android.util.Log.w(TAG, "live call could not start: $why")
        loop.onStartFailed()
    }

    private fun shutdown() {
        if (!running) return
        running = false
        tickJob?.cancel()
        probeJob?.cancel()
        audio.end()
    }

    private fun publish(notice: String? = ui.notice) {
        ui = ui.copy(phase = loop.phase, muted = loop.muted, route = audio.current, routes = audio.kinds, notice = notice)
        host.voiceCallChanged(ui)
    }

    private fun onConnectedOnce() {
        if (!running || probeJob != null) return
        probeJob = scope.launch { while (isActive && running) { delay(200); probeLevel() } }
    }

    // ---------------------------------------------------------------- loop effects (main thread)

    override fun send(event: String): Boolean {
        if (!channelOpen) return false
        val bytes = event.toByteArray(Charsets.UTF_8)
        onRtc { channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) }
        return true
    }

    override fun setMicEnabled(enabled: Boolean) {
        micEnabled = enabled
        onRtc { micTrack?.setEnabled(enabled) }
    }

    override fun setVoiceAudible(audible: Boolean) {
        voiceAudible = audible
        onRtc { adm?.setSpeakerMute(!audible) }
    }

    override fun interruptTurn() = host.interruptVoiceTurn()
    override fun submit(prompt: String, voiceContext: String) = host.submitLiveTurn(prompt, voiceContext)

    override fun phaseChanged(phase: VoiceCallLoop.Phase) {
        if (!running) return
        if (loop.connected) onConnectedOnce()
        publish(notice = if (loop.connected) null else ui.notice)
    }

    override fun closeSession() {
        // session.close, then the vendor's session.closed (bounded), then the transport; a request still in flight
        // is waited for first. The outcome comes back in liveSessionFinished.
        session.close()
    }

    override fun ended(reason: VoiceCallLoop.EndReason) {
        shutdown()
        host.voiceCallEnded(reason)
    }

    // ---------------------------------------------------------------- events from WebRTC (any thread → main)

    private fun onLiveEvent(raw: String) {
        val event = LiveEvent.parse(raw) ?: return
        // The session's own lifecycle hears these even after the call has ended (it may be closing).
        if (event is LiveEvent.Started) session.onStarted()
        if (event is LiveEvent.Closed) session.onClosed(event)
        main.post {
            if (!running) return@post
            if (event is LiveEvent.Error && event.code != VoiceLive.LATE_APPEND) android.util.Log.w(TAG, "live error: ${event.code}")
            if (event is LiveEvent.Error && event.code == VoiceLive.LATE_APPEND) return@post
            loop.onEvent(event)
        }
    }

    private fun transportLost() {
        session.onTransportLost()
        main.post { if (running) loop.onTransportLost() }
    }

    private var quietProbes = 0
    private var levelSpeaking = false

    private fun probeLevel() = onRtc {
        peer?.getStats { report ->
            val level = report.statsMap.values
                .firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
                ?.members?.get("audioLevel") as? Number
            main.post {
                if (!running || level == null) return@post
                val loud = level.toDouble() > LEVEL_SPEAKING
                quietProbes = if (loud) 0 else quietProbes + 1
                val speaking = loud || (levelSpeaking && quietProbes < 3)
                if (speaking != levelSpeaking) { levelSpeaking = speaking; loop.onVoiceLevel(speaking) }
            }
        }
    }

    // ---------------------------------------------------------------- WebRTC (rtc thread)

    private suspend fun openPeer(): String {
        initialize(context)
        val module = JavaAudioDeviceModule.builder(context.applicationContext)
            .setAudioAttributes(audio.voiceAttributes)
            .setAudioRecordErrorCallback(recordErrors)
            .createAudioDeviceModule()
        adm = module
        module.setSpeakerMute(!voiceAudible)
        val f = PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory()
        factory = f
        // No ICE servers, as the desktop: the vendor's answer carries public candidates.
        val config = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val pc = checkNotNull(f.createPeerConnection(config, peerObserver)) { "no peer connection" }
        peer = pc
        val constraints = MediaConstraints().apply {
            for (key in listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter")) {
                mandatory.add(MediaConstraints.KeyValuePair(key, "true"))
            }
        }
        val source = f.createAudioSource(constraints)
        micSource = source
        val track = f.createAudioTrack("hermes-mic", source)
        micTrack = track
        track.setEnabled(micEnabled)
        pc.addTrack(track, listOf("hermes-call"))
        // The event channel before the offer, so its m-line is negotiated.
        val dc = checkNotNull(pc.createDataChannel("oai-events", DataChannel.Init())) { "no data channel" }
        channel = dc
        dc.registerObserver(channelObserver(dc))
        val offer = awaitSdp { pc.createOffer(it, MediaConstraints()) }
        check(!disposed) { "closed" }
        awaitSet { pc.setLocalDescription(it, offer) }
        check(!disposed) { "closed" }
        // Trickle is fine: the vendor answers with the candidates it has.
        withTimeoutOrNull(ICE_GATHER_TIMEOUT_MS) { iceGathered.await() }
        check(!disposed) { "closed" }
        return checkNotNull(pc.localDescription?.description) { "no local offer" }
    }

    private suspend fun setRemote(sdp: String) {
        check(!disposed) { "closed" }
        val pc = checkNotNull(peer) { "closed" }
        awaitSet { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
    }

    private suspend fun awaitSdp(call: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { cont ->
        call(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) { if (cont.isActive) cont.resume(sdp) }
            override fun onCreateFailure(error: String?) { if (cont.isActive) cont.resumeWithException(IllegalStateException("offer failed")) }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        })
    }

    private suspend fun awaitSet(call: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { cont ->
        call(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {}
            override fun onCreateFailure(error: String?) {}
            override fun onSetSuccess() { if (cont.isActive) cont.resume(Unit) }
            override fun onSetFailure(error: String?) { if (cont.isActive) cont.resumeWithException(IllegalStateException("description refused")) }
        })
    }

    private fun teardown() {
        if (disposed) return
        disposed = true
        channelOpen = false
        runCatching { channel?.unregisterObserver() }
        runCatching { channel?.close() }
        runCatching { channel?.dispose() }
        // Closes the connection (the vendor session ends with it) and disposes its senders (the mic track) and receivers.
        runCatching { peer?.dispose() }
        runCatching { micSource?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        channel = null; peer = null; micSource = null; micTrack = null; factory = null; adm = null
        rtcExecutor.shutdown()
    }

    private val recordErrors = object : JavaAudioDeviceModule.AudioRecordErrorCallback {
        override fun onWebRtcAudioRecordInitError(errorMessage: String?) = micFailed()
        override fun onWebRtcAudioRecordStartError(errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?, errorMessage: String?) = micFailed()
        override fun onWebRtcAudioRecordError(errorMessage: String?) = micFailed()
    }

    private fun micFailed() {
        android.util.Log.w(TAG, "live mic failed")
        main.post { if (running) { if (loop.connected) loop.fail() else loop.onStartFailed() } }
    }

    private val peerObserver = object : PeerConnection.Observer {
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            when (newState) {
                PeerConnection.PeerConnectionState.FAILED -> transportLost()
                // Often a short network blip: only a disconnect that lasts counts as lost.
                PeerConnection.PeerConnectionState.DISCONNECTED -> main.postDelayed({
                    onRtc { if (peer?.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED) transportLost() }
                }, DISCONNECT_GRACE_MS)
                else -> Unit
            }
        }
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {
            if (newState == PeerConnection.IceGatheringState.COMPLETE) iceGathered.complete(Unit)
        }
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceCandidate(candidate: IceCandidate?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(dataChannel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
    }

    private fun channelObserver(dc: DataChannel) = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            when (runCatching { dc.state() }.getOrNull()) {
                DataChannel.State.OPEN -> { channelOpen = true; session.onChannelOpen() }
                DataChannel.State.CLOSED -> { channelOpen = false; transportLost() }
                else -> Unit
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return
            // The buffer is freed when this returns: copy it first.
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            onLiveEvent(String(bytes, Charsets.UTF_8))
        }
    }
}
