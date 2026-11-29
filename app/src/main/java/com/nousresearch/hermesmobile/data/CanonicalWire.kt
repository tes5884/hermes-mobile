package com.nousresearch.hermesmobile.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * The session wire of a gateway-served backend (the Webapp on `hermes gateway run`, Hermes' session authority).
 *
 * A backend says which wire it speaks in `gateway.ready`: `session_authority: true` is this one, anything else is the
 * standalone dashboard's legacy wire, which the app keeps speaking unchanged. On this wire every session verb is a
 * closed key set (an unknown key answers `4001 invalid_params` with `data.fields`), turn controls name the turn
 * (`execution_generation`), metadata edits are revision-fenced `session.mutate` calls, and approvals/questions travel
 * as `approval.request`/`clarify.request` EVENTS keyed by `prompt_id`, answered with `approval.respond`/`clarify.respond`.
 *
 * This class turns the app's legacy-shaped requests into that wire and keeps what it needs to do so (each session's
 * revision, generation, owner profile, attachment), so the rest of the app is unchanged. It ports the parts of Hermes
 * Desktop's own adapter (`apps/desktop/src/api/canonical-protocol.ts` + `api/client.ts`, v0.23.4) this app uses.
 *
 * Session ids are unique per gateway here (`local-<hash>`); state is keyed by session id alone.
 */
class CanonicalWire(
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val deliver: (ServerInteraction) -> Unit = {}
) {
    private class SessionState {
        var profile: String? = null
        var revision: Long? = null
        var generation: Long? = null
        var running: Boolean = false
        var attached: Boolean = false
        var confirmToken: String? = null
    }

    private data class Prompt(val kind: String, val sessionId: String, val generation: Long, val denyOnly: Boolean = false)

    private val sessions = HashMap<String, SessionState>()
    private val prompts = LinkedHashMap<String, Prompt>()
    private val settled = HashSet<String>()

    /** A new socket: no session is attached on it yet, and its prompts are re-delivered by the next resume. */
    @Synchronized
    fun reset() {
        sessions.values.forEach { it.attached = false }
        prompts.clear()
        settled.clear()
    }

    @Synchronized
    private fun state(sessionId: String): SessionState = sessions.getOrPut(sessionId) { SessionState() }

    @Synchronized
    fun knownGeneration(sessionId: String): Long? = sessions[sessionId]?.generation

    @Synchronized
    fun knownRevision(sessionId: String): Long? = sessions[sessionId]?.revision

    @Synchronized
    fun isPrompt(requestId: String): Boolean = prompts.containsKey(requestId) || requestId in settled

    /**
     * Sends one app request on this wire through [send] (one JSON-RPC call each) and returns the reply in the shape the
     * app reads. Some requests take more than one call (an edit is a rewind then the submit; a branch is the branch
     * then opening the new chat).
     */
    suspend fun execute(method: String, params: JSONObject, send: suspend (String, JSONObject) -> Any?): Any? {
        val p = JSONObject(params.toString())
        val sid = p.optString("session_id").takeIf { it.isNotBlank() }
        val profile = p.optString("profile").takeIf { it.isNotBlank() }
        if (sid != null && profile != null) synchronized(this) { state(sid).profile = profile }
        return when (method) {
            "session.create" -> {
                val result = send(method, createParams(p))
                adoptSnapshot(result, profile, attach = true)
                result
            }
            "session.resume" -> resume(p, send)
            "prompt.submit" -> submit(p, send)
            "session.interrupt", "session.steer" -> turnControl(method, p, send)
            "session.title" -> mutate(requireSession(sid, method), "rename", JSONObject().put("title", p.optString("title")), false, send, retryFence = true)
            "session.compress" -> {
                val payload = JSONObject()
                p.optString("focus_topic").takeIf { it.isNotBlank() }?.let { payload.put("focus", it) }
                mutate(requireSession(sid, method), "compress", payload, true, send)
            }
            "session.branch_stored" -> branch(p, send)
            "config.set" -> if (p.optString("key") == "model") modelPick(p, send) else send(method, p)
            "session.events.since" -> {
                // A sibling profile's session is answered by its own authority: name the owner the resume did.
                if (sid != null && profile == null) synchronized(this) { sessions[sid]?.profile }?.let { p.put("profile", it) }
                send(method, p)
            }
            else -> send(method, p)
        }
    }

    private fun requireSession(sid: String?, method: String): String =
        sid ?: throw GatewayRpcException("$method needs a session", code = 4001, data = JSONObject().put("reason", "invalid_params"))

    // ── session.create / session.resume ─────────────────────────────────────────────────────────────────────

    private fun createParams(p: JSONObject): JSONObject {
        // A canonical session outlives every socket: there is nothing to close on disconnect.
        p.remove("close_on_disconnect")
        if (p.optBoolean("room_plumbing", false)) p.put("follow_profile_config", true)
        p.remove("room_plumbing")
        p.optString("idempotency_key").takeIf { it.isNotBlank() }?.let { if (!p.has("request_id")) p.put("request_id", it) }
        p.remove("idempotency_key")
        p.remove("messages")
        if (!p.has("request_id")) p.put("request_id", newId())
        // The owner's create names the client family (cli/tui/gui/acp/tool/oneshot); a phone is a GUI client,
        // as Desktop sends it. The legacy `mobile` label has no slot there.
        p.put("source", "gui")
        return p
    }

    private suspend fun resume(p: JSONObject, send: suspend (String, JSONObject) -> Any?): Any? {
        p.remove("close_on_disconnect")
        p.remove("inline_images")
        p.remove("eager_build")
        if (p.has("lazy")) {
            p.remove("lazy")
            p.put("omit_messages", false)
        }
        val result = send("session.resume", p)
        adoptSnapshot(result, p.optString("profile").takeIf { it.isNotBlank() }, attach = true)
        return result
    }

    private suspend fun ensureAttached(sid: String, send: suspend (String, JSONObject) -> Any?) {
        val profile = synchronized(this) {
            val s = state(sid)
            if (s.attached && s.revision != null && s.generation != null) return
            s.profile
        }
        val params = JSONObject().put("session_id", sid).put("source", "mobile").put("defer_history", true).put("omit_messages", true)
        profile?.let { params.put("profile", it) }
        resume(params, send)
    }

    /** A create/resume snapshot: the session's fences now, and the prompts still waiting on it. */
    private fun adoptSnapshot(result: Any?, profile: String?, attach: Boolean) {
        val root = result as? JSONObject ?: return
        val sid = root.optString("session_id").takeIf { it.isNotBlank() } ?: return
        val waiting = mutableListOf<ServerInteraction>()
        synchronized(this) {
            val s = state(sid)
            if (profile != null) s.profile = profile
            root.optLongOrNull("revision")?.let { s.revision = it }
            root.optLongOrNull("execution_generation")?.let { s.generation = it }
            s.running = root.optBoolean("running", s.running)
            if (attach) s.attached = true
            val list = root.optJSONArray("prompts") ?: JSONArray()
            for (i in 0 until list.length()) {
                val prompt = list.optJSONObject(i) ?: continue
                promptInteraction(prompt.optString("kind") + ".request", sid, prompt, replayed = true)?.let { waiting += it }
            }
        }
        waiting.forEach(deliver)
    }

    // ── prompt.submit / turn controls ───────────────────────────────────────────────────────────────────────

    private suspend fun submit(p: JSONObject, send: suspend (String, JSONObject) -> Any?): Any? {
        val sid = requireSession(p.optString("session_id").takeIf { it.isNotBlank() }, "prompt.submit")
        ensureAttached(sid, send)
        // An edit (the legacy truncating submit) is the owner's revision-fenced rewind to that row, then a plain submit.
        if (TRUNCATE_KEYS.any { p.has(it) }) {
            val row = p.optLong("truncate_before_row_id", 0L)
            if (row <= 0L) {
                throw GatewayRpcException("This message is not saved yet; wait for it to settle, then edit it again", code = 4001,
                    data = JSONObject().put("reason", "invalid_params").put("field", "truncate_before_row_id"))
            }
            mutate(sid, "rewind", JSONObject().put("target_message_id", row), true, send)
            TRUNCATE_KEYS.forEach { p.remove(it) }
        }
        // `surface` is a per-turn HUD/voice-live marker here; the legacy `mobile` label is not one.
        if (p.has("surface") && p.optString("surface") !in SURFACES) p.remove("surface")
        // The owner admits identified input only: a fresh send gets a fresh id.
        if (!p.has("submission_id") && !p.has("input_id")) p.put("submission_id", newId())
        val wasRunning = synchronized(this) { state(sid).running }
        val result = send("prompt.submit", p)
        val root = result as? JSONObject ?: return result
        // The admission receipt: `queued` is every send's first state here. The app reads `queued` as "held for after
        // the current turn", which is true only when a turn was running or the app asked to queue.
        if (root.optString("status") == "queued" && !wasRunning && !p.optBoolean("queued", false)) root.put("status", "accepted")
        root.optLongOrNull("execution_generation")?.let { gen -> synchronized(this) { state(sid).let { if ((it.generation ?: -1) < gen) it.generation = gen } } }
        return root
    }

    private suspend fun turnControl(method: String, p: JSONObject, send: suspend (String, JSONObject) -> Any?): Any? {
        val sid = requireSession(p.optString("session_id").takeIf { it.isNotBlank() }, method)
        ensureAttached(sid, send)
        val explicit = p.has("execution_generation")
        if (!explicit) {
            val generation = knownGeneration(sid)
                ?: throw GatewayRpcException("This chat's turn is not known yet; reopen the chat", code = 4001,
                    data = JSONObject().put("reason", "stale_generation"))
            p.put("execution_generation", generation)
        }
        return try {
            send(method, p)
        } catch (error: GatewayRpcException) {
            // The refusal names the owner's current turn: one retry at it (our copy lagged an event behind).
            val newer = adoptRefusal(sid, error)
            if (explicit || !newer || error.reason() != "stale_generation") throw error
            p.put("execution_generation", knownGeneration(sid))
            send(method, p)
        }
    }

    // ── session.mutate (rename, compress, rewind, branch, model) ────────────────────────────────────────────

    private suspend fun mutate(
        sid: String,
        operation: String,
        payload: JSONObject,
        withGeneration: Boolean,
        send: suspend (String, JSONObject) -> Any?,
        retryFence: Boolean = false
    ): JSONObject {
        if (knownRevision(sid) == null || (withGeneration && knownGeneration(sid) == null)) ensureAttached(sid, send)
        fun build(): JSONObject {
            val (revision, generation, profile) = synchronized(this) { state(sid).let { Triple(it.revision, it.generation, it.profile) } }
            val params = JSONObject()
                .put("session_id", sid)
                .put("request_id", newId())
                .put("expected_revision", revision ?: throw GatewayRpcException("This chat's revision is not known yet; reopen the chat", code = 4001,
                    data = JSONObject().put("reason", "revision_conflict")))
                .put("operation", operation)
                .put("payload", payload)
            if (withGeneration) params.put("expected_generation", generation ?: throw GatewayRpcException("This chat's turn is not known yet; reopen the chat",
                code = 4001, data = JSONObject().put("reason", "stale_generation")))
            profile?.let { params.put("profile", it) }
            return params
        }
        val result = try {
            send("session.mutate", build())
        } catch (error: GatewayRpcException) {
            val newer = adoptRefusal(sid, error)
            // Re-applying a value (a title, a model) at the owner's current fences is harmless; a rewind/branch/compress is not.
            if (!retryFence || !newer || error.reason() !in FENCE_REASONS) throw error
            send("session.mutate", build())
        }
        val root = result as? JSONObject ?: JSONObject()
        root.optLongOrNull("revision")?.let { rev -> synchronized(this) { state(sid).let { if ((it.revision ?: -1) < rev) it.revision = rev } } }
        return root
    }

    private suspend fun branch(p: JSONObject, send: suspend (String, JSONObject) -> Any?): Any? {
        val parent = requireSession(p.optString("parent_session_id").ifBlank { p.optString("session_id") }.takeIf { it.isNotBlank() }, "session.branch_stored")
        p.optString("profile").takeIf { it.isNotBlank() }?.let { synchronized(this) { state(parent).profile = it } }
        val payload = JSONObject()
        p.optString("title").takeIf { it.isNotBlank() }?.let { payload.put("title", it) }
        val receipt = mutate(parent, "branch", payload, true, send)
        val child = receipt.optString("branched_session_id").takeIf { it.isNotBlank() }
            ?: throw GatewayRpcException("Hermes did not return the branched chat", code = 4001, data = JSONObject().put("reason", "invalid_params"))
        val open = JSONObject().put("session_id", child).put("source", "mobile").put("defer_history", true).put("omit_messages", true)
        p.optString("profile").takeIf { it.isNotBlank() }?.let { open.put("profile", it) }
        val snapshot = resume(open, send) as? JSONObject ?: JSONObject()
        return snapshot.put("parent_session_id", parent)
    }

    /** The picker's `config.set model "<model> --provider <id> --session"` is the owner's `model` mutation here. */
    private suspend fun modelPick(p: JSONObject, send: suspend (String, JSONObject) -> Any?): Any? {
        val sid = p.optString("session_id").takeIf { it.isNotBlank() } ?: return send("config.set", p)
        val pick = pickerModel(p.optString("value")) ?: return send("config.set", p)
        val token = synchronized(this) { state(sid).confirmToken }
        if (p.optBoolean("confirm_expensive_model", false) && token != null) pick.put("confirm", token)
        val receipt = mutate(sid, "model", pick, true, send, retryFence = true)
        synchronized(this) { state(sid).confirmToken = null }
        if (receipt.optString("status") == "confirmation_required" && receipt.optString("confirm").isNotBlank()) {
            // The owner wrote nothing: answer in the legacy handshake so the app's confirm dialog asks, and keep the
            // token for its resend.
            synchronized(this) { state(sid).confirmToken = receipt.optString("confirm") }
            receipt.put("confirm_required", true)
        }
        if (receipt.optString("status") == "deferred") receipt.put("deferred", true)
        if (!receipt.has("value")) receipt.put("value", pick.optString("model"))
        return receipt
    }

    // ── events, prompts, answers ────────────────────────────────────────────────────────────────────────────

    /**
     * One event on this wire (live or replayed): keeps the session's fences and running state, and hands an
     * `approval.request`/`clarify.request` to the app as the server request it already knows how to show.
     */
    fun observeEvent(type: String, sessionId: String?, payload: JSONObject, envelopeGeneration: Long?, replayed: Boolean) {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
        var interaction: ServerInteraction? = null
        synchronized(this) {
            val s = state(sid)
            val generation = envelopeGeneration ?: payload.optLongOrNull("execution_generation")
            if (generation != null && (s.generation ?: -1) < generation) s.generation = generation
            payload.optLongOrNull("revision")?.let { rev -> if (type == "session.info" || (s.revision ?: -1) < rev) s.revision = rev }
            when (type) {
                "message.start" -> s.running = true
                "message.complete", "error" -> s.running = false
                "session.info" -> if (payload.has("running")) s.running = payload.optBoolean("running", s.running)
                "approval.settled", "clarify.settled" -> payload.optString("prompt_id").takeIf { it.isNotBlank() }?.let {
                    // Answered elsewhere (another viewer, a timeout): a late tap here sends nothing.
                    if (prompts.remove(it) != null) settled += it
                }
            }
            if (type == "approval.request" || type == "clarify.request") {
                interaction = promptInteraction(type, sid, payload, replayed)
            }
        }
        interaction?.let(deliver)
    }

    /** Must hold the monitor. Null for a malformed prompt or one already delivered on this socket. */
    private fun promptInteraction(type: String, sid: String, prompt: JSONObject, replayed: Boolean): ServerInteraction? {
        val id = prompt.optString("prompt_id").takeIf { it.isNotBlank() } ?: return null
        val kind = when (type) { "approval.request" -> "approval"; "clarify.request" -> "clarify"; else -> return null }
        if (prompts.containsKey(id) || id in settled) return null
        val generation = prompt.optLongOrNull("execution_generation") ?: state(sid).generation ?: return null
        // A proposed file edit (ACP `edit`): the phone can't show the whole edit and its paths, so it may only deny it
        // (Shomer, vc98). Offered as Deny-only, and any answer to it goes out as deny.
        val proposesEdit = kind == "approval" && prompt.has("edit") && !prompt.isNull("edit")
        prompts[id] = Prompt(kind, sid, generation, denyOnly = proposesEdit)
        val choices = if (proposesEdit) JSONArray().put("deny") else prompt.optJSONArray("choices") ?: JSONArray()
        val params = JSONObject().put("session_id", sid)
        if (kind == "approval") {
            params.put("request_id", id)
                .put("command", prompt.optString("command"))
                .put("description", prompt.optString("description"))
                .put("choices", choices)
                .put("allow_permanent", (0 until choices.length()).any { choices.optString(it) == "always" })
            if (proposesEdit) params.put("edit", prompt.opt("edit"))
        } else {
            params.put("question", prompt.optString("question"))
                .put("choices", choices)
                .put("multi_select", prompt.optBoolean("multi_select", false))
        }
        prompt.optLongOrNull("timeout_s")?.let { params.put("timeout_s", it) }
        return ServerInteraction(requestId = id, method = kind, params = params, replayed = replayed)
    }

    /**
     * The app answered (or declined) a prompt this wire delivered: `approval.respond`/`clarify.respond` with the turn
     * the prompt belongs to. Returns false when [requestId] is not one of this wire's prompts (a real server request).
     */
    suspend fun answer(requestId: String, result: JSONObject?, send: suspend (String, JSONObject) -> Any?): Boolean {
        val (prompt, profile) = synchronized(this) {
            if (settled.remove(requestId)) return true
            val prompt = prompts.remove(requestId) ?: return false
            prompt to sessions[prompt.sessionId]?.profile
        }
        val params = JSONObject()
            .put("session_id", prompt.sessionId)
            .put("execution_generation", prompt.generation)
            .put("prompt_id", requestId)
        profile?.let { params.put("profile", it) }
        if (prompt.kind == "approval") {
            val choice = result?.optString("choice").orEmpty()
            params.put("choice", if (!prompt.denyOnly && choice in APPROVAL_CHOICES) choice else "deny")
            send("approval.respond", params)
        } else {
            // A skip/cancel is the empty answer the owner records as skipped.
            val answers = result?.optJSONObject("answers")
            val first = answers?.keys()?.asSequence()?.firstOrNull()
            val answer = when {
                result != null && result.has("answer") -> result.optString("answer")
                answers != null && first != null -> answers.optString(first)
                else -> ""
            }
            params.put("answer", answer)
            send("clarify.respond", params)
        }
        return true
    }

    /** A refusal that names the owner's current fences: adopt them. True when either moved forward. */
    private fun adoptRefusal(sid: String, error: GatewayRpcException): Boolean {
        val data = error.data as? JSONObject ?: return false
        var moved = false
        synchronized(this) {
            val s = state(sid)
            data.optLongOrNull("revision")?.let { if ((s.revision ?: -1) < it) { s.revision = it; moved = true } }
            data.optLongOrNull("execution_generation")?.let { if ((s.generation ?: -1) < it) { s.generation = it; moved = true } }
        }
        return moved
    }

    private fun GatewayRpcException.reason(): String =
        (data as? JSONObject)?.optString("reason")?.takeIf { it.isNotBlank() } ?: message.orEmpty()

    companion object {
        /** The legacy truncating-submit keys (edit / regenerate); the owner's cut is a `rewind` mutation instead. */
        val TRUNCATE_KEYS = listOf(
            "confirm_truncate", "confirm_empty_truncate", "confirm_deep_truncate", "truncate_before_row_id",
            "truncate_before_message_id", "truncate_before_user_ordinal", "rebind_survivor_row_ids"
        )
        /** `gateway/session_surface.py SURFACES`. */
        val SURFACES = setOf("hud", "voice-live")
        val APPROVAL_CHOICES = setOf("once", "session", "always", "deny")
        private val FENCE_REASONS = setOf("revision_conflict", "stale_generation")

        /** The client's event for an answer to one of this wire's prompts that Hermes did not confirm (Shomer t_5a8bbbfa). */
        const val ANSWER_UNCONFIRMED = "prompt.answer_unconfirmed"

        /**
         * [answer] took the prompt off this wire before its `approval.respond`/`clarify.respond` went out, so when that RPC
         * fails, or gets no reply within the answer timeout, the prompt cannot be answered here again and the app must not
         * keep treating it as answered. The payload of [ANSWER_UNCONFIRMED]: `prompt_id`, `timed_out` (the answer may still
         * have gone in) and `message`. A timeout is a [kotlinx.coroutines.TimeoutCancellationException], a cancellation that
         * is NOT the client closing; any other cancellation is the client shutting down: null, nothing left to tell.
         */
        fun answerUnconfirmed(requestId: String, error: Throwable): JSONObject? {
            val timedOut = error is kotlinx.coroutines.TimeoutCancellationException
            if (error is kotlinx.coroutines.CancellationException && !timedOut) return null
            val message = if (timedOut) "Hermes didn't confirm your answer." else error.message?.takeIf { it.isNotBlank() } ?: "Hermes did not take the answer"
            return JSONObject().put("prompt_id", requestId).put("timed_out", timedOut).put("message", message)
        }

        /** `<model> --provider <id> [--session]` -> `{model, provider}`; anything else stays a config.set. */
        fun pickerModel(value: String): JSONObject? {
            val tokens = value.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            val rest = if (tokens.lastOrNull() == "--session") tokens.dropLast(1) else tokens
            if (rest.size != 3 || rest[0].startsWith("-") || rest[1] != "--provider" || rest[2].startsWith("-")) return null
            return JSONObject().put("model", rest[0]).put("provider", rest[2])
        }
    }
}
