package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.LiveEvent
import com.nousresearch.hermesmobile.data.LiveFragment
import com.nousresearch.hermesmobile.data.VoiceLive
import com.nousresearch.hermesmobile.data.VoiceLiveStatus
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** GPT-Live's pure rules: the server's status, the data-channel events, the delegation turn, commentary chunks. */
class VoiceLiveRulesTest {
    private fun status(json: String) = VoiceLiveStatus.parse(JSONObject(json))

    @Test fun liveOnlyWhenTheProfileSelectsItAndHasAKey() {
        val ready = status("""{"ok":true,"mode":"gpt-live","available":true,"reason":null,"model":"gpt-live-1","voice":"marin"}""")
        assertTrue(VoiceLive.useLive(ready))
        assertEquals("marin", ready!!.voice)
        assertNull(ready.reason)
        // Otto's state today: gpt-live selected, no key yet -> the chained call.
        val noKey = status("""{"ok":true,"mode":"gpt-live","available":false,"reason":"no OpenAI API key","model":"gpt-live-1","voice":"marin"}""")
        assertFalse(VoiceLive.useLive(noKey))
        assertEquals("no OpenAI API key", noKey!!.reason)
        // A key but chained selected (desktop keeps Fish): the server's switch wins.
        assertFalse(VoiceLive.useLive(status("""{"ok":true,"mode":"chained","available":true}""")))
        // Unknown modes, failures and older servers -> chained.
        assertEquals("chained", status("""{"ok":true,"mode":"weird","available":true}""")!!.mode)
        assertNull(status("""{"ok":false}"""))
        assertNull(VoiceLiveStatus.parse(null))
        assertFalse(VoiceLive.useLive(null))
    }

    @Test fun dataChannelEventsParse() {
        assertEquals(LiveEvent.Started("sess_1"), LiveEvent.parse("""{"type":"session.started","session":{"id":"sess_1"}}"""))
        assertEquals(LiveEvent.Transcript(LiveFragment(true, "hi ", 10, 20)),
            LiveEvent.parse("""{"type":"session.input_transcript.delta","delta":"hi ","start_ms":10,"end_ms":20}"""))
        assertEquals(LiveEvent.Transcript(LiveFragment(false, "Sure.", 30, 40)),
            LiveEvent.parse("""{"type":"session.output_transcript.delta","delta":"Sure.","start_ms":30,"end_ms":40}"""))
        assertEquals(LiveEvent.Delegation("del_9"),
            LiveEvent.parse("""{"type":"session.delegation.created","delegation":{"id":"del_9","type":"client","target":"backend"}}"""))
        assertNull(LiveEvent.parse("""{"type":"session.delegation.created","delegation":{}}"""))
        assertEquals(LiveEvent.Error(VoiceLive.LATE_APPEND, "late"),
            LiveEvent.parse("""{"type":"error","error":{"code":"context_injection_incomplete","message":"late"}}"""))
        assertEquals(LiveEvent.Error("", "GPT-Live error"), LiveEvent.parse("""{"type":"error","error":{"code":null}}"""))
        assertEquals(LiveEvent.Closed("idle_timeout", 42.5),
            LiveEvent.parse("""{"type":"session.closed","reason":"idle_timeout","usage":{"seconds":42.5}}"""))
        assertEquals(LiveEvent.Closed("closed", null), LiveEvent.parse("""{"type":"session.closed"}"""))
        assertNull(LiveEvent.parse("""{"type":"response.audio.delta"}"""))
        assertNull(LiveEvent.parse("not json"))
    }

    @Test fun theDelegationIsTheLastUserWordsPlusTheSpokenExchange() {
        val ctx = listOf(
            LiveFragment(true, "Book the ", 0, 1), LiveFragment(true, "dentist for Friday.", 1, 2),
            LiveFragment(false, "Friday at ten?", 3, 4),
            LiveFragment(true, "  Thursday,\n not Friday ", 5, 6)
        )
        val (prompt, context) = VoiceLive.delegationPrompt(ctx)
        assertEquals("Thursday, not Friday", prompt)
        assertEquals("User: Book the dentist for Friday.\nVoice assistant: Friday at ten?\nUser: Thursday, not Friday", context)
        // No user words at all: the tail of the transcript stands in.
        assertEquals("Voice assistant: Hello", VoiceLive.delegationPrompt(listOf(LiveFragment(false, "Hello", 0, 1))).first)
        assertEquals("" to "", VoiceLive.delegationPrompt(emptyList()))
    }

    @Test fun theContextWindowKeepsTheLastFiveMinutesAndEightyFragments() {
        val old = LiveFragment(true, "old", 0, 1_000)
        val recent = (1..100).map { LiveFragment(it % 2 == 0, "w$it", 400_000L + it, 400_000L + it) }
        val window = VoiceLive.contextWindow(listOf(old) + recent)
        assertEquals(80, window.size)
        assertFalse(window.contains(old))
        assertEquals("w100", window.last().text)
        assertTrue(VoiceLive.contextWindow(emptyList()).isEmpty())
    }

    @Test fun repliesAreChunkedOnSentencesUnderTheVendorCap() {
        assertEquals(emptyList<String>(), VoiceLive.chunkForCommentary("   "))
        assertEquals(listOf("One. Two."), VoiceLive.chunkForCommentary(" One.\n Two. "))
        val sentence = "x".repeat(30) + "."
        val chunks = VoiceLive.chunkForCommentary(List(10) { sentence }.joinToString(" "), limit = 70)
        assertTrue(chunks.all { it.length <= 70 })
        assertEquals(List(10) { sentence }.joinToString(" "), chunks.joinToString(" "))
        // One sentence longer than the cap is cut hard.
        assertEquals(listOf("a".repeat(10), "a".repeat(10), "a".repeat(5)), VoiceLive.chunkForCommentary("a".repeat(25), limit = 10))
    }

    @Test fun theHistorySeedKeepsTheNewestTurnsWithinBudget() {
        val turns = listOf(false to "first question", true to "first answer", false to "  ", false to "second\nquestion")
        val seed = VoiceLive.toLiveHistory(turns)
        assertEquals(3, seed.length())
        val first = seed.getJSONObject(0)
        assertEquals("message", first.getString("type"))
        assertEquals("user", first.getString("role"))
        assertEquals("input_text", first.getJSONArray("content").getJSONObject(0).getString("type"))
        assertEquals("output_text", seed.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("type"))
        assertEquals("second question", seed.getJSONObject(2).getJSONArray("content").getJSONObject(0).getString("text"))
        // The budget keeps the newest and stops at the first that doesn't fit.
        val tight = VoiceLive.toLiveHistory(listOf(false to "a".repeat(50), true to "b".repeat(30), false to "c".repeat(30)), maxChars = 70)
        assertEquals(2, tight.length())
        assertEquals("b".repeat(30), tight.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(1, VoiceLive.toLiveHistory(turns, maxMessages = 1).length())
    }

    @Test fun clientEventsHaveTheVendorShape() {
        val say = JSONObject(VoiceLive.commentary("del_1", "Done.", "say_1"))
        assertEquals("session.commentary.append", say.getString("type"))
        assertEquals("del_1", say.getString("delegation_id"))
        assertEquals("Done.", say.getString("content"))
        assertEquals("say_1", say.getString("event_id"))
        assertTrue(JSONObject(VoiceLive.commentary(null, "x", "say_2")).isNull("delegation_id"))
        val think = JSONObject(VoiceLive.thinking("del_1", "a\n  b", "think_1"))
        assertEquals("session.thinking.append", think.getString("type"))
        assertEquals("a b", think.getString("content"))
        assertEquals("session.input_audio.mute", JSONObject(VoiceLive.mute(true, "m")).getString("type"))
        assertEquals("session.input_audio.unmute", JSONObject(VoiceLive.mute(false, "u")).getString("type"))
        assertEquals("session.close", JSONObject(VoiceLive.close()).getString("type"))
    }

    /** The key never reaches the phone: the engine only talks to the dashboard's session route and logs no SDP or id. */
    @Test fun theEngineNeverHandlesTheKeyOrLogsTheSession() {
        val engine = File("src/main/java/com/nousresearch/hermesmobile/features/VoiceLiveEngine.kt").readText()
        assertTrue(engine.contains("\"/api/audio/voice-live/session\""))
        assertFalse(engine.contains("api.openai.com"))
        assertFalse(engine.contains("Authorization"))
        assertFalse(engine.contains("OPENAI"))
        val logs = Regex("Log\\.[wdie]\\([^\\n]*").findAll(engine).map { it.value }.toList()
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.none { it.contains("sdp", ignoreCase = true) || it.contains("session.id") || it.contains("message") || it.contains("answer") })
        // Hang-up closes the vendor session (LiveSession: session.close + session.closed) and tears the transport down.
        assertTrue(engine.contains("session.close()"))
        assertTrue(engine.contains("peer?.dispose()"))
    }
}
