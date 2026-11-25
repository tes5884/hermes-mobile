package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.*
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The client picks the wire from `gateway.ready`: the old dashboard's frames are untouched, the Webapp's are canonical. */
class GatewayWireSelectionTest {
    class Wire : WebSocket.Factory {
        val sockets = CopyOnWriteArrayList<Socket>()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket = Socket(request, listener).also(sockets::add)
    }
    class Socket(private val req: Request, val listener: WebSocketListener) : WebSocket {
        val frames = CopyOnWriteArrayList<JSONObject>()
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { frames += JSONObject(text); return true }
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() {}
        fun ready(authority: Boolean) {
            val payload = JSONObject().put("heartbeat", false)
            if (authority) payload.put("session_authority", true)
            listener.onMessage(this, JSONObject().put("jsonrpc", "2.0").put("method", "event")
                .put("params", JSONObject().put("type", "gateway.ready").put("payload", payload)).toString())
        }
        fun event(type: String, sid: String, payload: JSONObject, generation: Long) =
            listener.onMessage(this, JSONObject().put("jsonrpc", "2.0").put("method", "event").put("params", JSONObject()
                .put("type", type).put("session_id", sid).put("payload", payload).put("execution_generation", generation)).toString())
        fun reply(id: String, result: JSONObject) = listener.onMessage(this, JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString())
        fun error(id: String, error: JSONObject) = listener.onMessage(this, JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", error).toString())
        fun last(method: String) = frames.last { it.optString("method") == method }
    }
    class Events : HermesGatewayListener {
        val requests = CopyOnWriteArrayList<ServerInteraction>()
        override fun onServerRequest(request: ServerInteraction) { requests += request }
    }

    private fun client(w: Wire, e: Events) = HermesGatewayClient(
        GatewayConfig(baseUrl = "https://gateway.example", authMode = GatewayAuthMode.NONE), e, { null },
        socketFactory = w, reconnectDelayMillis = { 10L }, handshakeTimeoutMillis = 5000, clockMillis = { System.nanoTime() / 1_000_000 }
    )
    private suspend fun until(condition: () -> Boolean) = withTimeout(3000) { while (!condition()) delay(5) }

    private fun resumeParams() = JSONObject().put("session_id", "s1").put("profile", "ezra").put("source", "mobile")
        .put("close_on_disconnect", false).put("defer_history", true).put("omit_messages", true).put("inline_images", false)

    @Test fun oldDashboardGetsTheLegacyResumeUnchanged() = runBlocking {
        val w = Wire(); val e = Events(); val c = client(w, e)
        try {
            c.connect(); until { w.sockets.size == 1 }; val s = w.sockets[0]; s.ready(authority = false)
            val pending = async { c.requestObject("session.resume", resumeParams()) }
            until { s.frames.any { it.optString("method") == "session.resume" } }
            val params = s.last("session.resume").getJSONObject("params")
            assertTrue(params.has("close_on_disconnect")); assertTrue(params.has("inline_images")); assertFalse(c.canonicalWire)
            s.reply(s.last("session.resume").getString("id"), JSONObject().put("session_id", "s1"))
            pending.await(); Unit
        } finally { c.close() }
    }

    @Test fun webappGetsTheCanonicalResumeAndApprovalsAnswerWithRespond() = runBlocking {
        val w = Wire(); val e = Events(); val c = client(w, e)
        try {
            c.connect(); until { w.sockets.size == 1 }; val s = w.sockets[0]; s.ready(authority = true)
            val pending = async { c.requestObject("session.resume", resumeParams()) }
            until { s.frames.any { it.optString("method") == "session.resume" } }
            val frame = s.last("session.resume")
            assertFalse(frame.getJSONObject("params").has("close_on_disconnect")); assertFalse(frame.getJSONObject("params").has("inline_images"))
            assertTrue(c.canonicalWire)
            s.reply(frame.getString("id"), JSONObject().put("session_id", "s1").put("stored_session_id", "s1").put("revision", 1).put("execution_generation", 1))
            pending.await()

            s.event("approval.request", "s1", JSONObject().put("kind", "approval").put("prompt_id", "p1").put("execution_generation", 2)
                .put("command", "rm -rf /tmp/x").put("description", "delete").put("choices", org.json.JSONArray(listOf("once", "deny"))), 2)
            until { e.requests.isNotEmpty() }
            assertEquals("approval", e.requests.single().method); assertEquals("p1", e.requests.single().requestId)
            c.respond("p1", JSONObject().put("choice", "once"))
            until { s.frames.any { it.optString("method") == "approval.respond" } }
            val answer = s.last("approval.respond").getJSONObject("params")
            assertEquals("p1", answer.getString("prompt_id")); assertEquals(2L, answer.getLong("execution_generation")); assertEquals("once", answer.getString("choice"))
            // No JSON-RPC response frame for a prompt the gateway sent as an event.
            assertTrue(s.frames.none { it.optString("id") == "p1" && it.has("result") })
        } finally { c.close() }
    }

    @Test fun aCanonicalFileEditGoesOutAsADenyWhateverIsTapped() = runBlocking {
        val w = Wire(); val e = Events(); val c = client(w, e)
        try {
            c.connect(); until { w.sockets.size == 1 }; val s = w.sockets[0]; s.ready(authority = true)
            val pending = async { c.requestObject("session.resume", resumeParams()) }
            until { s.frames.any { it.optString("method") == "session.resume" } }
            s.reply(s.last("session.resume").getString("id"), JSONObject().put("session_id", "s1").put("stored_session_id", "s1").put("revision", 1).put("execution_generation", 1))
            pending.await()
            s.event("approval.request", "s1", JSONObject().put("kind", "approval").put("prompt_id", "e1").put("execution_generation", 2)
                .put("command", "Edit app/config.py").put("description", "Approve proposed file change")
                .put("choices", org.json.JSONArray(listOf("once", "deny")))
                .put("edit", JSONObject().put("path", "app/config.py").put("old_text", "a").put("new_text", "b")), 2)
            until { e.requests.isNotEmpty() }
            val request = e.requests.single()
            assertEquals(listOf("deny"), ApprovalCards.choices(request.params)); assertEquals(listOf("deny"), ApprovalCards.dialogChoices(request.params))
            c.respond("e1", JSONObject().put("choice", "once"))
            until { s.frames.any { it.optString("method") == "approval.respond" } }
            assertEquals("deny", s.last("approval.respond").getJSONObject("params").getString("choice"))
        } finally { c.close() }
    }

    @Test fun compatibilityStripsAnOptionalKeyTheCanonicalRefusalNames() = runBlocking {
        val w = Wire(); val e = Events(); val c = client(w, e)
        try {
            c.connect(); until { w.sockets.size == 1 }; val s = w.sockets[0]; s.ready(authority = false)
            val compat = GatewayCompatibility(c)
            val pending = async { compat.requestObject("session.resume", JSONObject().put("session_id", "s1"), linkedMapOf("inline_images" to false, "source" to "mobile")) }
            until { s.frames.any { it.optString("method") == "session.resume" } }
            s.error(s.last("session.resume").getString("id"), JSONObject().put("code", 4001).put("message", "invalid_params")
                .put("data", JSONObject().put("reason", "invalid_params").put("fields", org.json.JSONArray(listOf("inline_images")))))
            until { s.frames.count { it.optString("method") == "session.resume" } == 2 }
            val second = s.last("session.resume")
            assertFalse(second.getJSONObject("params").has("inline_images")); assertEquals("mobile", second.getJSONObject("params").getString("source"))
            s.reply(second.getString("id"), JSONObject().put("ok", true))
            assertTrue(pending.await().getBoolean("ok"))
        } finally { c.close() }
    }
}
