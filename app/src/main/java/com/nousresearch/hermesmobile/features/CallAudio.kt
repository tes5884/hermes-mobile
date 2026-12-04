package com.nousresearch.hermesmobile.features

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.nousresearch.hermesmobile.data.CallRouteKind
import com.nousresearch.hermesmobile.data.CallRoutes

/**
 * The phone-call side of a call's audio, shared by both engines (chained and GPT-Live): audio focus (a ringing phone
 * call holds the call, it resumes after) and routing in MODE_IN_COMMUNICATION to the earpiece, the speaker, a wired
 * or a Bluetooth headset, following headsets as they come and go. Main thread only.
 */
class CallAudio(context: Context, private val listener: Listener) {
    interface Listener {
        /** Another app took the audio; [permanent] = it is not coming back. */
        fun onFocusLost(permanent: Boolean)
        fun onFocusGained()
        /** A route appeared, vanished or was switched: republish the screen. */
        fun onRoutesChanged()
    }

    private val main = Handler(Looper.getMainLooper())
    private val am = context.getSystemService(AudioManager::class.java)
    private var active = false

    val voiceAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    val current: CallRouteKind? get() = router.current
    val kinds: List<CallRouteKind> get() = router.kinds

    /** Takes the audio (false, nothing changed: it can't be had, e.g. a phone call is on) and starts routing. */
    fun start(): Boolean {
        if (!requestFocus()) return false
        active = true
        router.start()
        return true
    }

    fun select(kind: CallRouteKind) = router.select(kind)

    fun end() {
        if (!active) return
        active = false
        router.end()
        focusRequest?.let { am.abandonAudioFocusRequest(it) }
    }

    // ---------------------------------------------------------------- audio focus

    private var focusRequest: AudioFocusRequest? = null

    private fun requestFocus(): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(voiceAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ change ->
                if (!active) return@setOnAudioFocusChangeListener
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> listener.onFocusLost(permanent = true)
                    // A phone call ringing or another call app: hold, resume when it gives the audio back.
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> listener.onFocusLost(permanent = false)
                    // A notification sound: keep talking.
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> Unit
                    AudioManager.AUDIOFOCUS_GAIN -> { router.reapply(); listener.onFocusGained() }
                }
            }, main)
            .build()
        focusRequest = request
        return am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    // ---------------------------------------------------------------- routing

    private val router = Router()

    private inner class Router {
        private var previousMode = AudioManager.MODE_NORMAL
        var current: CallRouteKind? = null
            private set
        var kinds: List<CallRouteKind> = emptyList()
            private set
        private val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refresh()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refresh()
        }

        fun start() {
            previousMode = am.mode
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            kinds = available()
            CallRoutes.preferred(kinds)?.let { select(it) }
            am.registerAudioDeviceCallback(callback, main)
        }

        /** After a phone call the system put the mode back: take the call audio again. */
        fun reapply() {
            if (!active) return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            current?.let { select(it) }
        }

        private fun refresh() {
            if (!active) return
            val before = kinds
            kinds = available()
            val next = CallRoutes.next(current, before, kinds)
            if (next != null && next != current) select(next)
            listener.onRoutesChanged()
        }

        private fun kindOf(type: Int): CallRouteKind? = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> CallRouteKind.EARPIECE
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallRouteKind.SPEAKER
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> CallRouteKind.WIRED
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> CallRouteKind.BLUETOOTH
            else -> if (Build.VERSION.SDK_INT >= 31 && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    type == AudioDeviceInfo.TYPE_HEARING_AID)) CallRouteKind.BLUETOOTH else null
        }

        private fun available(): List<CallRouteKind> {
            val found = if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices.mapNotNull { kindOf(it.type) }
            else listOf(CallRouteKind.EARPIECE, CallRouteKind.SPEAKER) +
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { kindOf(it.type) }
            return CallRouteKind.entries.filter { it in found }
        }

        @Suppress("DEPRECATION")
        fun select(kind: CallRouteKind) {
            if (Build.VERSION.SDK_INT >= 31) {
                val device = am.availableCommunicationDevices.firstOrNull { kindOf(it.type) == kind } ?: return
                if (am.setCommunicationDevice(device)) current = kind
            } else {
                if (kind == CallRouteKind.BLUETOOTH) {
                    am.isSpeakerphoneOn = false
                    am.startBluetoothSco(); am.isBluetoothScoOn = true
                } else {
                    if (am.isBluetoothScoOn) { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
                    am.isSpeakerphoneOn = kind == CallRouteKind.SPEAKER
                }
                current = kind
            }
        }

        @Suppress("DEPRECATION")
        fun end() {
            runCatching { am.unregisterAudioDeviceCallback(callback) }
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else {
                if (am.isBluetoothScoOn) { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
                am.isSpeakerphoneOn = false
            }
            am.mode = previousMode
        }
    }
}
