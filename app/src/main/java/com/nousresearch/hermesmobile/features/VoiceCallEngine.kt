package com.nousresearch.hermesmobile.features

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.nousresearch.hermesmobile.data.BargeDetector
import com.nousresearch.hermesmobile.data.BargePhase
import com.nousresearch.hermesmobile.data.CallEngine
import com.nousresearch.hermesmobile.data.CallMic
import com.nousresearch.hermesmobile.data.CallRouteKind
import com.nousresearch.hermesmobile.data.CallTurns
import com.nousresearch.hermesmobile.data.HermesHttpException
import com.nousresearch.hermesmobile.data.HermesRestClient
import com.nousresearch.hermesmobile.data.MicCapture
import com.nousresearch.hermesmobile.data.MicRecorder
import com.nousresearch.hermesmobile.data.VoiceCallLoop
import com.nousresearch.hermesmobile.data.VoiceCallUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume

/**
 * The audio side of a live call with one bot, over the gateway relay (the profile's own STT/TTS providers; no keys
 * on the phone): `POST /api/audio/transcribe` for each utterance (16 kHz mono WAV) and `POST /api/audio/speak` per
 * sentence as the reply streams, the same per-sentence path Hermes Desktop uses for providers without a PCM stream
 * (AllModels has none, and the dashboard's speak-stream needs ffmpeg on its PATH to decode their MP3).
 *
 * Audio runs as a phone call: MODE_IN_COMMUNICATION, the VOICE_COMMUNICATION mic (platform echo cancellation) and
 * voice-call playback, routed to the earpiece, speaker, a wired or a Bluetooth headset; audio focus holds the call
 * while a phone call rings and resumes after. The microphone foreground service ([VoiceCallService]) keeps it
 * alive with the screen off. Everything touching [loop] runs on the main thread.
 */
class VoiceCallEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val rest: HermesRestClient,
    private val profile: String,
    private val botLabel: String,
    private val host: Host
) : VoiceCallLoop.Effects, CallEngine {
    interface Host {
        fun submitVoiceTurn(text: String, interrupted: Boolean)
        fun interruptVoiceTurn()
        fun voiceCallChanged(ui: VoiceCallUi)
        fun voiceCallEnded(reason: VoiceCallLoop.EndReason)
    }

    private val main = Handler(Looper.getMainLooper())
    val loop = VoiceCallLoop(this)
    override val turns: CallTurns get() = loop
    private val lease = "mobile-call:${UUID.randomUUID()}"
    private var ui = VoiceCallUi(profile = profile, label = botLabel)
    private var tickJob: Job? = null
    @Volatile private var running = false

    /** Focus and routing, shared with the GPT-Live engine. */
    private val audio = CallAudio(context, object : CallAudio.Listener {
        override fun onFocusLost(permanent: Boolean) { loop.onAudioFocusLost(permanent); if (!permanent) publish() }
        override fun onFocusGained() { loop.onAudioFocusGained(); publish() }
        override fun onRoutesChanged() { if (running) publish() }
    })
    private val voiceAttributes: AudioAttributes get() = audio.voiceAttributes

    // ---------------------------------------------------------------- lifecycle

    /** Starts the call. Returns false (nothing started) when the audio can't be had (e.g. a phone call is on). */
    fun start(turnRunning: Boolean): Boolean {
        if (!audio.start()) return false
        running = true
        tickJob = scope.launch { while (isActive && running) { delay(250); loop.onTick() } }
        scope.launch(Dispatchers.IO) { runCatching { leaseOn("stt", true); leaseOn("tts", true) } }
        loop.start(turnRunning)
        publish()
        return true
    }

    override fun hangUp() = loop.hangUp()
    override fun chatClosed() = loop.chatClosed()
    override fun setMuted(muted: Boolean) { loop.setMuted(muted); publish() }
    override fun selectRoute(kind: CallRouteKind) { audio.select(kind); publish() }

    private fun shutdown() {
        if (!running) return
        running = false
        tickJob?.cancel()
        speaker.stop()
        mic.pause()
        audio.end()
        scope.launch(NonCancellable + Dispatchers.IO) {
            withTimeoutOrNull(10_000) { runCatching { leaseOn("stt", false) }; runCatching { leaseOn("tts", false) } }
        }
    }

    private suspend fun leaseOn(kind: String, active: Boolean) {
        try { rest.scopedApi(profile, "/api/audio/$kind-lease", "POST", JSONObject().put("lease", lease).put("active", active), 60) }
        catch (e: HermesHttpException) { if (e.status !in listOf(404, 405, 501)) throw e }
    }

    private fun publish(notice: String? = ui.notice) {
        ui = ui.copy(phase = loop.phase, muted = loop.muted, route = audio.current, routes = audio.kinds, notice = notice)
        host.voiceCallChanged(ui)
    }

    // ---------------------------------------------------------------- loop effects (main thread)

    private var armToken = 0L

    override fun armMic() { armToken++; mic.arm(armToken) }
    override fun pauseMic() { armToken++; mic.pause() }
    override fun stopSpeech() = speaker.stop()
    override fun speak(sentence: String) = speaker.say(sentence)
    override fun interruptTurn() = host.interruptVoiceTurn()
    override fun submit(text: String, interrupted: Boolean) { publish(notice = null); host.submitVoiceTurn(text, interrupted) }
    override fun phaseChanged(phase: VoiceCallLoop.Phase) { if (running) publish(notice = if (phase == VoiceCallLoop.Phase.CAPTURING) null else ui.notice) }
    override fun notice(notice: VoiceCallLoop.Notice) = publish(notice = when (notice) {
        VoiceCallLoop.Notice.DIDNT_CATCH -> context.getString(com.nousresearch.hermesmobile.R.string.call_didnt_catch)
        VoiceCallLoop.Notice.TRANSCRIBE_FAILED -> context.getString(com.nousresearch.hermesmobile.R.string.call_stt_failed)
    })

    override fun ended(reason: VoiceCallLoop.EndReason) {
        shutdown()
        host.voiceCallEnded(reason)
    }

    override fun transcribe(wav: ByteArray, token: Long) {
        scope.launch {
            val text = try {
                val dataUrl = withContext(Dispatchers.Default) { "data:audio/wav;base64," + Base64.encodeToString(wav, Base64.NO_WRAP) }
                rest.scopedApi(profile, "/api/audio/transcribe", "POST",
                    JSONObject().put("data_url", dataUrl).put("mime_type", "audio/wav"), 90).optString("transcript").trim()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("HermesCall", "transcribe failed: ${e.message}"); null }
            loop.onTranscript(token, text)
        }
    }

    // ---------------------------------------------------------------- speaking

    private val speaker = Speaker()

    /**
     * Sentences in order: each is synthesized by the gateway (one ahead of playback) and played as soon as the one
     * before it ends. [stop] cuts the sound at once and drops everything queued.
     */
    private inner class Speaker {
        @Volatile var playing = false
            private set
        private var generation = 0L
        private var texts: Channel<String>? = null
        private var job: Job? = null
        private var player: MediaPlayer? = null
        private var outstanding = 0
        private var started = false

        fun say(sentence: String) {
            val channel = texts ?: Channel<String>(Channel.UNLIMITED).also { texts = it; launch(it, generation) }
            outstanding++
            channel.trySend(sentence)
        }

        private fun launch(channel: Channel<String>, gen: Long) {
            val audio = Channel<File?>(capacity = 1)
            started = false
            job = scope.launch {
                launch {
                    for (text in channel) {
                        val file = runCatching { synthesize(text) }.onFailure {
                            if (it is kotlinx.coroutines.CancellationException) throw it
                            android.util.Log.w("HermesCall", "speak failed: ${it.message}")
                        }.getOrNull()
                        audio.send(file)
                    }
                    audio.close()
                }
                for (file in audio) {
                    if (gen != generation) { file?.delete(); continue }
                    if (file != null) play(file, gen)
                    finishOne(gen)
                }
            }
        }

        private fun finishOne(gen: Long) {
            if (gen != generation) return
            outstanding = (outstanding - 1).coerceAtLeast(0)
            if (outstanding == 0) { started = false; loop.onPlaybackIdle() }
        }

        private suspend fun synthesize(text: String): File {
            val result = rest.scopedApi(profile, "/api/audio/speak", "POST", JSONObject().put("text", text.take(4_000)), 90)
            val dataUrl = result.optString("data_url")
            require(dataUrl.startsWith("data:") && dataUrl.contains(",")) { "no audio" }
            val ext = when (result.optString("mime_type").substringBefore(';')) {
                "audio/ogg" -> ".ogg"; "audio/wav" -> ".wav"; "audio/flac" -> ".flac"; else -> ".mp3"
            }
            return withContext(Dispatchers.IO) {
                File.createTempFile("hermes-call-", ext, context.cacheDir).also {
                    it.writeBytes(Base64.decode(dataUrl.substringAfter(','), Base64.DEFAULT))
                }
            }
        }

        private suspend fun play(file: File, gen: Long) {
            try {
                suspendCancellableCoroutine { cont ->
                    val mp = MediaPlayer()
                    player = mp
                    fun done() {
                        playing = false
                        if (player === mp) player = null
                        runCatching { mp.release() }
                        if (cont.isActive) cont.resume(Unit)
                    }
                    cont.invokeOnCancellation { main.post { done() } }
                    try {
                        mp.setAudioAttributes(voiceAttributes)
                        mp.setDataSource(file.path)
                        mp.setOnPreparedListener {
                            if (gen != generation) { done(); return@setOnPreparedListener }
                            playing = true
                            it.start()
                            if (!started) { started = true; loop.onPlaybackStarted() }
                        }
                        mp.setOnCompletionListener { done() }
                        mp.setOnErrorListener { _, _, _ -> done(); true }
                        mp.prepareAsync()
                    } catch (e: Exception) { done() }
                }
            } finally { file.delete() }
        }

        fun stop() {
            generation++
            texts?.close()
            texts = null
            job?.cancel()
            job = null
            player?.let { runCatching { it.stop() }; runCatching { it.release() } }
            player = null
            playing = false
            outstanding = 0
        }
    }

    // ---------------------------------------------------------------- listening

    private val mic = Mic()

    /**
     * The microphone is on only while the call listens ([CallMic]): every arm opens a NEW AudioRecord (fresh
     * pre-roll, barge detector, capture); every pause (mute, hold, transcribing, end) stops it at once and its reader
     * releases it and drops every buffer, so the system mic indicator goes off and nothing said meanwhile is
     * recorded. Blocks go through [MicCapture]: the barge detector (the speaker tells it whether the bot is audible),
     * the 1.2 s pre-roll so the first syllable isn't lost, capture until quiet. Events carry the arm token they
     * started under, so one overtaken by a newer arm/pause on the main thread is dropped.
     */
    private inner class Mic {
        private val rate = 16_000
        private val block = rate * BargeDetector.BLOCK_MS / 1000
        private val calls = CallMic(
            open = { AndroidRecorder() },
            blockSamples = block,
            playing = { speaker.playing },
            emit = { t, e ->
                when (e) {
                    is MicCapture.Event.SpeechStart -> {
                        val barge = e.phase == BargePhase.PLAYBACK
                        main.post { if (running && t == armToken) loop.onSpeechStart(barge) }
                    }
                    is MicCapture.Event.Utterance -> {
                        val wav = e.wav
                        main.post { if (running && t == armToken) loop.onUtterance(wav) }
                    }
                }
            },
            failed = { t, e ->
                android.util.Log.w("HermesCall", "mic failed: ${e.message}")
                main.post { if (running && t == armToken) loop.fail() }
            },
            rate = rate
        )

        fun arm(t: Long) = calls.arm(t)
        fun pause() = calls.pause()

        /** One AudioRecord (VOICE_COMMUNICATION + echo canceller + noise suppressor) for one listening window. */
        @android.annotation.SuppressLint("MissingPermission") // the call button asks for RECORD_AUDIO first
        private inner class AndroidRecorder : MicRecorder {
            private val rec: AudioRecord
            private val aec: AcousticEchoCanceler?
            private val ns: NoiseSuppressor?

            init {
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, block * 2 * 8))
                if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("microphone unavailable") }
                aec = if (AcousticEchoCanceler.isAvailable()) runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull() else null
                ns = if (NoiseSuppressor.isAvailable()) runCatching { NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull() else null
            }

            override fun start() = rec.startRecording()
            override fun read(buf: ShortArray): Int = rec.read(buf, 0, buf.size)
            override fun stop() = rec.stop()
            override fun release() {
                runCatching { aec?.release() }; runCatching { ns?.release() }
                rec.release()
            }
        }
    }
}
