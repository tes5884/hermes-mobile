package com.nousresearch.hermesmobile.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * GPT-Live calls (Hermes `voice.voice_chat_mode: gpt-live`, `speech/voice/live.py`): one full-duplex OpenAI voice
 * model listens and speaks over WebRTC and delegates every real request to Hermes. The phone holds the media session
 * and the `oai-events` data channel; the dashboard exchanges the SDP offer for an answer with the OpenAI key, which
 * never reaches the phone. Each `session.delegation.created` becomes a normal turn in the bot's chat (surface
 * `voice-live` + `voice_context`), and the reply streams back as `session.commentary.append` for the voice to say.
 *
 * This file is the pure part (parsing, prompts, chunking), a port of the desktop's `lib/voice-live.ts` and
 * `use-voice-live-conversation.ts`, unit-tested on the JVM.
 */

/** `GET /api/audio/voice-live/status?profile=`: non-secret (never the key). */
data class VoiceLiveStatus(
    val mode: String,
    val available: Boolean,
    val reason: String?,
    val model: String,
    val voice: String
) {
    companion object {
        /** Null for anything that is not an ok answer (an older server without the route = chained). */
        fun parse(o: JSONObject?): VoiceLiveStatus? {
            if (o == null || !o.optBoolean("ok")) return null
            return VoiceLiveStatus(
                mode = if (o.optString("mode") == VoiceLive.GPT_LIVE) VoiceLive.GPT_LIVE else "chained",
                available = o.optBoolean("available"),
                reason = o.optString("reason").takeIf { o.has("reason") && !o.isNull("reason") && it.isNotBlank() },
                model = o.optString("model"),
                voice = o.optString("voice")
            )
        }
    }
}

/** One transcript delta from the live session: the user's words or the voice's. */
data class LiveFragment(val user: Boolean, val text: String, val startMs: Long, val endMs: Long)

/** What arrives on the `oai-events` data channel (only the kinds the call acts on). */
sealed class LiveEvent {
    data class Started(val sessionId: String?) : LiveEvent()
    data class Transcript(val fragment: LiveFragment) : LiveEvent()
    data class Delegation(val id: String) : LiveEvent()
    data class Error(val code: String, val message: String) : LiveEvent()
    data class Closed(val reason: String, val usageSeconds: Double?) : LiveEvent()

    companion object {
        /** Null: not JSON, or an event the call ignores. */
        fun parse(raw: String): LiveEvent? {
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            return when (val type = o.optString("type")) {
                "session.started" -> Started(o.optJSONObject("session")?.optString("id")?.takeIf { it.isNotBlank() })
                "session.input_transcript.delta", "session.output_transcript.delta" -> Transcript(
                    LiveFragment(
                        user = type == "session.input_transcript.delta",
                        text = o.optString("delta"),
                        startMs = o.optLong("start_ms"),
                        endMs = o.optLong("end_ms")
                    )
                )
                "session.delegation.created" ->
                    o.optJSONObject("delegation")?.optString("id")?.takeIf { it.isNotBlank() }?.let { Delegation(it) }
                "error" -> {
                    val e = o.optJSONObject("error")
                    LiveEvent.Error(e?.optString("code").orEmpty().takeUnless { it == "null" }.orEmpty(),
                        e?.optString("message")?.takeIf { it.isNotBlank() } ?: "GPT-Live error")
                }
                "session.closed" -> Closed(
                    o.optString("reason").ifBlank { "closed" },
                    o.optJSONObject("usage")?.takeIf { it.has("seconds") }?.optDouble("seconds")
                )
                else -> null
            }
        }
    }
}

object VoiceLive {
    const val GPT_LIVE = "gpt-live"
    /** Vendor cap: 500 tokens per append; ~4 chars a token, with headroom. */
    const val APPEND_CHAR_LIMIT = 1_400
    /** How much of the spoken conversation rides with each delegation. */
    const val CONTEXT_WINDOW_MS = 5 * 60_000L
    const val CONTEXT_MAX_FRAGMENTS = 80
    /** The gateway keeps this much `voice_context` (gateway/session_surface.py). */
    const val VOICE_CONTEXT_LIMIT = 6_000
    /** Error code the vendor sends for appends that land after our own close: noise. */
    const val LATE_APPEND = "context_injection_incomplete"
    const val NO_RESULT = "Hermes finished that request without a spoken result."
    const val COULD_NOT_REACH = "Sorry, I could not reach Hermes for that request."

    /**
     * Whether the call uses GPT-Live: the profile must have a key (`available`) AND select `gpt-live`, so the
     * server's voice_chat_mode stays the switch (Otto turns it on or off per profile, no new APK). To gate on the
     * key alone (e.g. ezra back on `chained` for the desktop's Fish voice), set [requireMode] false: that one line.
     */
    val requireMode: Boolean = true

    fun useLive(status: VoiceLiveStatus?): Boolean =
        status != null && status.available && (!requireMode || status.mode == GPT_LIVE)

    /** A reply split into append-sized chunks on sentence boundaries (desktop `chunkForCommentary`). */
    fun chunkForCommentary(text: String, limit: Int = APPEND_CHAR_LIMIT): List<String> {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= limit) return listOf(clean)
        val chunks = mutableListOf<String>()
        var current = ""
        for (sentence in clean.split(Regex("(?<=[.!?])\\s+"))) {
            if (sentence.length > limit) {
                if (current.isNotEmpty()) { chunks += current; current = "" }
                var i = 0
                while (i < sentence.length) { chunks += sentence.substring(i, minOf(sentence.length, i + limit)); i += limit }
                continue
            }
            val candidate = if (current.isEmpty()) sentence else "$current $sentence"
            if (candidate.length > limit) { chunks += current; current = sentence } else current = candidate
        }
        if (current.isNotEmpty()) chunks += current
        return chunks
    }

    /**
     * The seed for a new live session from the chat (text turns only, newest kept): `[{type:message, role,
     * content:[{type:input_text|output_text, text}]}]`, at most [maxMessages] and [maxChars] in all.
     */
    fun toLiveHistory(turns: List<Pair<Boolean, String>>, maxMessages: Int = 24, maxChars: Int = 6_000): JSONArray {
        val out = ArrayList<JSONObject>()
        var budget = maxChars
        for ((assistant, raw) in turns.asReversed()) {
            val text = raw.replace(Regex("\\s+"), " ").trim().take(1_200)
            if (text.isEmpty()) continue
            if (out.size >= maxMessages || budget - text.length < 0) break
            budget -= text.length
            out.add(0, JSONObject()
                .put("type", "message")
                .put("role", if (assistant) "assistant" else "user")
                .put("content", JSONArray().put(JSONObject().put("type", if (assistant) "output_text" else "input_text").put("text", text))))
        }
        return JSONArray(out)
    }

    /** The recent conversation, oldest first, bounded by time and count. */
    fun contextWindow(transcript: List<LiveFragment>): List<LiveFragment> {
        val last = transcript.lastOrNull() ?: return emptyList()
        val floor = last.endMs - CONTEXT_WINDOW_MS
        return transcript.filter { it.endMs >= floor }.takeLast(CONTEXT_MAX_FRAGMENTS)
    }

    /**
     * The Hermes turn for a delegation (desktop `delegationPrompt`): `prompt` is what the user said last (the chat's
     * user row), `context` the recent spoken exchange (model input only, never the stored row).
     */
    fun delegationPrompt(context: List<LiveFragment>): Pair<String, String> {
        val turns = ArrayList<Pair<Boolean, StringBuilder>>()
        for (f in context) {
            val last = turns.lastOrNull()
            if (last != null && last.first == f.user) last.second.append(f.text) else turns += f.user to StringBuilder(f.text)
        }
        fun squash(s: CharSequence) = s.toString().replace(Regex("\\s+"), " ").trim()
        val prompt = turns.lastOrNull { it.first }?.second?.let(::squash).orEmpty()
        val transcript = turns
            .map { (user, text) -> "${if (user) "User" else "Voice assistant"}: ${squash(text)}" }
            .filterNot { it.endsWith(": ") }
            .joinToString("\n")
        return (prompt.ifEmpty { transcript.takeLast(400) }) to transcript.takeLast(VOICE_CONTEXT_LIMIT)
    }

    // ---- client events (data channel, JSON text) -------------------------------------------------------------

    /** A result the voice says aloud (paraphrased). */
    fun commentary(delegationId: String?, content: String, eventId: String): String = JSONObject()
        .put("type", "session.commentary.append").put("content", content).put("event_id", eventId)
        .put("delegation_id", delegationId ?: JSONObject.NULL).toString()

    /** Quiet progress the voice may mention ("still working"). */
    fun thinking(delegationId: String?, content: String, eventId: String): String = JSONObject()
        .put("type", "session.thinking.append")
        .put("content", content.replace(Regex("\\s+"), " ").trim().take(APPEND_CHAR_LIMIT)).put("event_id", eventId)
        .put("delegation_id", delegationId ?: JSONObject.NULL).toString()

    fun mute(muted: Boolean, eventId: String): String = JSONObject()
        .put("type", if (muted) "session.input_audio.mute" else "session.input_audio.unmute").put("event_id", eventId).toString()

    fun close(): String = JSONObject().put("type", "session.close").toString()
}
