package com.nousresearch.hermesmobile.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * What one legacy runtime may still hold for its next `prompt.submit`: the photos this app queued there that no turn
 * has taken yet ([paths]), and how many `image.attach_bytes` calls are still unanswered or ended without an answer
 * ([unknown]: the gateway may have queued a photo whose path the app never learned).
 */
data class LegacyHeld(val paths: List<String> = emptyList(), val unknown: Int = 0) {
    val empty: Boolean get() = paths.isEmpty() && unknown <= 0
}

/** Where the ledger lives: one value per runtime id (null removes it). */
interface LegacyImageDisk {
    fun read(key: String): String?
    fun write(key: String, value: String?)
}

class MemoryLegacyImageDisk : LegacyImageDisk {
    private val rows = HashMap<String, String>()
    override fun read(key: String): String? = synchronized(rows) { rows[key] }
    override fun write(key: String, value: String?) {
        synchronized(rows) { if (value == null) rows.remove(key) else rows[key] = value }
    }
}

/** On the phone, so a photo queued before the app was killed is still cleared before the chat's next send. */
class PrefsLegacyImageDisk(context: Context) : LegacyImageDisk {
    private val prefs = context.applicationContext.getSharedPreferences("hermes_mobile_legacy_images", Context.MODE_PRIVATE)
    override fun read(key: String): String? = prefs.getString(key, null)
    override fun write(key: String, value: String?) {
        val edit = prefs.edit()
        if (value == null) edit.remove(key) else edit.putString(key, value)
        check(edit.commit()) { "Could not save the photo ledger. Nothing was sent." }
    }
}

/**
 * A legacy runtime may still hold a photo from a message that did not go, and it could not be cleared. Thrown before
 * `prompt.submit` leaves, so the outbox keeps the message as not sent ([OwnerRefusal.holdFor]).
 */
class LegacyImagesHeldException(message: String) : GatewayNotSentException(message)

/**
 * The photos the app queued on a legacy runtime (Shomer t_3d8c0eca).
 *
 * On the standalone dashboard's legacy wire `image.attach_bytes` QUEUES the photo on the runtime session, and the next
 * `prompt.submit` there takes every queued photo, whoever sends it (`tui_gateway/prompt_turn.py`). So when photo A
 * attached and photo B failed, A stayed queued: a later text-only message would carry it, and sending the failed
 * message again would queue a second copy.
 *
 * Every photo is written here before its attach (as unknown) and named once the gateway answers, and leaves only when
 * a turn took it (a `prompt.submit` receipt) or `image.detach` confirmed it is gone. Before any `prompt.submit` on the
 * runtime, everything held except the photos of that very send is detached first; what cannot be confirmed gone stops
 * the send (fail closed: nothing goes out rather than a photo you did not send with it). The canonical wire queues
 * nothing (attach only stages; the turn takes only what `attachments` names), so none of this applies there.
 */
class LegacyImageLedger(private val disk: LegacyImageDisk = MemoryLegacyImageDisk()) {
    private val lock = Any()

    fun held(runtimeId: String): LegacyHeld = synchronized(lock) { load(runtimeId) }

    /** Before `image.attach_bytes`: until it answers, the gateway may queue a photo the app cannot name. */
    fun attaching(runtimeId: String) = update(runtimeId) { it.copy(unknown = it.unknown + 1) }

    /** The gateway answered with the path it queued. */
    fun attached(runtimeId: String, path: String) =
        update(runtimeId) { it.copy(paths = it.paths + path, unknown = (it.unknown - 1).coerceAtLeast(0)) }

    /** The gateway answered that it queued nothing (an RPC error, or the request never left). */
    fun refused(runtimeId: String) = update(runtimeId) { it.copy(unknown = (it.unknown - 1).coerceAtLeast(0)) }

    /** A `prompt.submit` receipt: that turn took every photo queued on the runtime (the gate left only its own). */
    fun consumed(runtimeId: String) = update(runtimeId) { LegacyHeld() }

    /**
     * One `image.attach_bytes` on a legacy runtime ([request] sends it): on the ledger as unknown before it leaves, named
     * by the path the gateway answers. An RPC error (the handler queues last, after every check) or a request that never
     * left queued nothing; a timeout or a dropped connection may have queued a photo, which stays unknown until the
     * runtime's count rules it out.
     */
    suspend fun attach(runtimeId: String, request: suspend () -> JSONObject): JSONObject {
        attaching(runtimeId)
        val reply = try {
            request()
        } catch (t: Throwable) {
            if (t is GatewayRpcException || t is GatewayNotSentException) refused(runtimeId)
            throw t
        }
        val path = reply.optString("path").takeUnless { it == "null" }.orEmpty()
        when {
            path.isNotBlank() -> attached(runtimeId, path)
            reply.has("attached") && !reply.optBoolean("attached", false) -> refused(runtimeId)
        }
        return reply
    }

    /**
     * Right before a legacy `prompt.submit` on [runtimeId] (it takes every photo queued there): detaches whatever an
     * earlier send left, keeping only [keep], this send's own photos. Anything that goes wrong, the ledger's disk
     * included, throws [LegacyImagesHeldException]: prompt.submit has not left, so the message is kept as not sent.
     */
    suspend fun beforeSubmit(runtimeId: String, keep: Set<String>, detach: suspend (String) -> Int) {
        try {
            clear(runtimeId, keep, detach)
        } catch (t: Throwable) {
            if (t is GatewayNotSentException) throw t
            if (t is CancellationException && !currentCoroutineContext().isActive) throw t
            throw LegacyImagesHeldException("Could not check that no earlier photo is waiting in this chat (${t.message}). Nothing was sent.")
        }
    }

    /**
     * The gateway's receipt for a legacy `prompt.submit`: the turn (or its queue entry) took the photos. A disk that
     * cannot record it must not turn a delivered message into a failure: the stale paths are only detached again (a
     * no-op on the gateway) before the next send.
     */
    fun afterReceipt(runtimeId: String) {
        runCatching { consumed(runtimeId) }
    }

    /**
     * Detaches everything held on [runtimeId] except [keep] (the photos of the send about to go). [detach] calls
     * `image.detach` and returns the reply's `count` (photos still queued on the runtime); it throws when the gateway
     * did not answer. Throws [LegacyImagesHeldException] when anything may still be queued that the send did not attach.
     */
    suspend fun clear(runtimeId: String, keep: Set<String>, detach: suspend (String) -> Int) {
        val before = held(runtimeId)
        if (before.empty) return
        var failure: Throwable? = null
        var count: Int? = null
        for (path in before.paths.filterNot { it in keep }) {
            try {
                count = detach(path)
                // Confirmed gone: off the ledger now, so a later failure does not detach it again.
                update(runtimeId) { held -> held.copy(paths = held.paths - path) }
            } catch (t: Throwable) {
                // The sender itself cancelled (not a request timeout): stop, the rest stays held.
                if (t is CancellationException && !currentCoroutineContext().isActive) throw t
                failure = t
            }
        }
        if (failure == null && before.unknown > 0) {
            // A photo whose path the app never learned can only be ruled out by the runtime's count: with every named
            // photo detached, nothing beyond this send's own may remain. A path no queue holds asks for the count alone.
            try {
                val queued = count ?: detach(PROBE_PATH)
                if (queued in 0..keep.size) update(runtimeId) { held -> held.copy(unknown = 0) }
            } catch (t: Throwable) {
                if (t is CancellationException && !currentCoroutineContext().isActive) throw t
                failure = t
            }
        }
        val after = held(runtimeId)
        if (after.paths.any { it !in keep } || after.unknown > 0) {
            throw LegacyImagesHeldException(
                "Hermes may still hold a photo from a message that was not sent, and it could not be cleared" +
                    (failure?.message?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") +
                    ". Nothing was sent, so it cannot go out with this message. Try again in a moment."
            )
        }
    }

    private fun update(runtimeId: String, change: (LegacyHeld) -> LegacyHeld) = synchronized(lock) {
        val next = change(load(runtimeId))
        disk.write(runtimeId, if (next.empty) null else encode(next))
    }

    private fun load(runtimeId: String): LegacyHeld {
        val raw = disk.read(runtimeId) ?: return LegacyHeld()
        // An unreadable row is treated as a photo of unknown path: cleared only by the runtime's count.
        return runCatching {
            val o = JSONObject(raw)
            val paths = o.optJSONArray("paths") ?: JSONArray()
            LegacyHeld((0 until paths.length()).map { paths.getString(it) }, o.optInt("unknown", 0))
        }.getOrElse { LegacyHeld(unknown = 1) }
    }

    private fun encode(held: LegacyHeld): String =
        JSONObject().put("paths", JSONArray(held.paths)).put("unknown", held.unknown).toString()

    companion object {
        /** No queued photo has this path (the gateway queues absolute paths): detaching it only reads the count. */
        const val PROBE_PATH = "hermes-mobile:count-probe"
    }
}
