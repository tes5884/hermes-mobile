package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.CallScreenAwake
import com.nousresearch.hermesmobile.data.VoiceCallLoop
import com.nousresearch.hermesmobile.data.VoiceCallUi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Tzvi, 12-04: the screen stays on for the whole call (chained and GPT-Live) and nothing holds it after. */
class CallScreenAwakeTest {
    private val call = VoiceCallUi(profile = "ezra", label = "Ezra")

    @Test fun offWithNoCall() {
        assertFalse(CallScreenAwake.keepOn(null))
    }

    @Test fun onInEveryLivePhase() {
        VoiceCallLoop.Phase.values().filter { it != VoiceCallLoop.Phase.ENDED }.forEach {
            assertTrue("phase $it", CallScreenAwake.keepOn(call.copy(phase = it)))
        }
        assertTrue(CallScreenAwake.keepOn(call.copy(muted = true)))
    }

    @Test fun offOnceTheCallHasEnded() {
        assertFalse(CallScreenAwake.keepOn(call.copy(phase = VoiceCallLoop.Phase.ENDED)))
    }

    /** Wired at the app root, so it holds wherever the user goes during the call, not only on the call screen. */
    @Test fun appRootKeepsTheScreenOnFromTheCallState() {
        val src = File("src/main/java/com/nousresearch/hermesmobile/HermesMobileApp.kt").readText()
        val root = src.substringAfter("fun HermesMobileApp(").substringBefore("val drawerState")
        assertTrue(root.contains("KeepScreenOnWhile(com.nousresearch.hermesmobile.data.CallScreenAwake.keepOn(s.voiceCall))"))
    }
}
