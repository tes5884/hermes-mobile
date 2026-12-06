package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.GatewayRpcException
import com.nousresearch.hermesmobile.data.LegacyImageDisk
import com.nousresearch.hermesmobile.data.LegacyImageLedger
import com.nousresearch.hermesmobile.data.LegacyImagesHeldException
import com.nousresearch.hermesmobile.data.MemoryLegacyImageDisk
import com.nousresearch.hermesmobile.data.OwnerRefusal
import com.nousresearch.hermesmobile.data.PromptImages
import com.nousresearch.hermesmobile.data.QueuedPrompt
import com.nousresearch.hermesmobile.data.StagedImage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Shomer t_3d8c0eca: on the legacy wire `image.attach_bytes` QUEUES each photo on the runtime and the next
 * `prompt.submit` there takes every queued photo. With photo A attached and photo B failed, A stayed queued: a later
 * text-only message carried it, and sending the failed message again queued a second copy.
 *
 * [LegacyRuntime] is the legacy session as `tui_gateway` keeps it: `_queue_attached_image` appends to `attached_images`,
 * `image.detach` removes a path and answers `{detached, count}`, `prompt_turn` takes the whole list. [send] is the
 * app's order: each attach through the ledger (as `HermesRepository.attachImageBytes`), a failure releasing what went
 * (as `HermesViewModel.releaseLegacyImagesAfter`), the gate before the submit and the receipt after it (as
 * `HermesRepository.submitPrompt`).
 */
class LegacyPhotoCleanupTest {
    private val rt = "rt-legacy-1"

    private class LegacyRuntime {
        val queued = mutableListOf<String>()
        val turns = mutableListOf<List<String>>()
        private var n = 0
        /** Photo name -> what its attach does instead of answering. */
        val attachFails = mutableMapOf<String, suspend () -> Nothing>()
        /** The attach queues the photo, then its answer is lost (timeout / dropped socket). */
        val attachLost = mutableSetOf<String>()
        var detachFails: (suspend () -> Nothing)? = null
        var submitFails: (suspend () -> Nothing)? = null
        /** The submit is taken (the turn runs), then its answer is lost. */
        var submitLost = false
        var detachCalls = 0

        suspend fun attach(name: String): JSONObject {
            attachFails[name]?.let { it() }
            val path = "/home/u/.hermes/profiles/ezra/cache/images/upload_${++n}_$name"
            queued += path
            if (name in attachLost) timeout()
            return JSONObject().put("attached", true).put("path", path).put("count", queued.size)
        }

        suspend fun detach(path: String): Int {
            detachCalls++
            detachFails?.let { it() }
            queued.remove(path)
            return queued.size
        }

        suspend fun submit(): JSONObject {
            submitFails?.let { it() }
            turns += queued.toList()
            queued.clear()
            if (submitLost) timeout()
            return JSONObject().put("status", "started")
        }
    }

    private companion object {
        /** A real request timeout (a TimeoutCancellationException, its sender still alive). */
        suspend fun timeout(): Nothing = withTimeout(1) { awaitCancellation() }
        fun rpc(message: String): Nothing = throw GatewayRpcException(message, 5027)
    }

    /** One send of photos + text, in the app's order; the result says what the turn took. */
    private suspend fun send(ledger: LegacyImageLedger, gw: LegacyRuntime, photos: List<String>, release: Boolean = true): Result<Unit> {
        val staged = mutableListOf<StagedImage>()
        try {
            for (p in photos) staged += PromptImages.staged(ledger.attach(rt) { gw.attach(p) }, p)
        } catch (t: Throwable) {
            if (release && OwnerRefusal.holdFor(t, false) != QueuedPrompt.HOLD_UNCONFIRMED) {
                runCatching { ledger.clear(rt, emptySet()) { gw.detach(it) } }
            }
            return Result.failure(t)
        }
        var submitted = false
        return try {
            submitted = true
            ledger.beforeSubmit(rt, staged.mapTo(HashSet()) { it.path }) { gw.detach(it) }
            gw.submit()
            ledger.afterReceipt(rt)
            Result.success(Unit)
        } catch (t: Throwable) {
            if (release && OwnerRefusal.holdFor(t, submitted) != QueuedPrompt.HOLD_UNCONFIRMED) {
                runCatching { ledger.clear(rt, emptySet()) { gw.detach(it) } }
            }
            Result.failure(t)
        }
    }

    private fun names(turn: List<String>) = turn.map { it.substringAfterLast('_') }

    @Test fun aPartialMultiPhotoFailureLeavesNothingForTheNextTextMessage() = runBlocking {
        val gw = LegacyRuntime().apply { attachFails["b.jpg"] = { rpc("write failed: disk full") } }
        val ledger = LegacyImageLedger()
        val failed = send(ledger, gw, listOf("a.jpg", "b.jpg"))
        assertTrue(failed.isFailure)
        assertEquals(QueuedPrompt.HOLD_NOT_SENT, OwnerRefusal.holdFor(failed.exceptionOrNull(), false))
        assertEquals("A was taken back at once", emptyList<String>(), gw.queued)
        assertTrue(ledger.held(rt).empty)

        // You discard it and send words alone: the turn carries no photo.
        assertTrue(send(ledger, gw, emptyList()).isSuccess)
        assertEquals(listOf(emptyList<String>()), gw.turns)
    }

    @Test fun aCleanupThatDidNotAnswerIsDoneBeforeTheNextText() = runBlocking {
        val gw = LegacyRuntime().apply {
            attachFails["b.jpg"] = { rpc("unsupported image extension: .heic") }
            detachFails = { timeout() }
        }
        val ledger = LegacyImageLedger()
        assertTrue(send(ledger, gw, listOf("a.jpg", "b.jpg")).isFailure)
        assertEquals("A still queued on the runtime", 1, gw.queued.size)
        assertEquals(1, ledger.held(rt).paths.size)

        // The next text goes only once A is confirmed gone.
        gw.detachFails = null
        assertTrue(send(ledger, gw, emptyList()).isSuccess)
        assertEquals(listOf(emptyList<String>()), gw.turns)
        assertTrue(ledger.held(rt).empty)
    }

    @Test fun aCleanupThatStillFailsStopsTheTextAsNotSent() = runBlocking {
        val gw = LegacyRuntime().apply {
            attachFails["b.jpg"] = { rpc("write failed") }
            detachFails = { timeout() }
        }
        val ledger = LegacyImageLedger()
        assertTrue(send(ledger, gw, listOf("a.jpg", "b.jpg")).isFailure)

        val text = send(ledger, gw, emptyList())
        val e = text.exceptionOrNull()
        assertTrue("fails closed: $e", e is LegacyImagesHeldException)
        // Refused before prompt.submit left, though the outbox already marked it submitted: kept as "not sent".
        assertEquals(QueuedPrompt.HOLD_NOT_SENT, OwnerRefusal.holdFor(e, submitted = true))
        assertEquals("no turn ran", emptyList<List<String>>(), gw.turns)
        assertEquals(1, gw.queued.size)
    }

    @Test fun sendingTheFailedMessageAgainCarriesEachPhotoOnce() = runBlocking {
        // B's upload fails transiently and the app is killed before it can take A back (no release): A stays queued,
        // and only the ledger on the phone remembers it.
        val disk = MemoryLegacyImageDisk()
        val gw = LegacyRuntime().apply { attachFails["b.jpg"] = { rpc("Gateway busy") } }
        assertTrue(send(LegacyImageLedger(disk), gw, listOf("a.jpg", "b.jpg"), release = false).isFailure)
        assertEquals(1, gw.queued.size)

        // Send again (a new process, the same disk): A from the first try is detached before the submit.
        gw.attachFails.clear()
        assertTrue(send(LegacyImageLedger(disk), gw, listOf("a.jpg", "b.jpg")).isSuccess)
        assertEquals(1, gw.turns.size)
        assertEquals(listOf("a.jpg", "b.jpg"), names(gw.turns.single()))
        assertTrue(LegacyImageLedger(disk).held(rt).empty)
    }

    @Test fun aPhotoWhoseAttachAnswerWasLostBlocksUntilTheRuntimeHoldsNone() = runBlocking {
        // B's attach queued it, but the answer timed out: the app never learned B's path.
        val gw = LegacyRuntime().apply { attachLost += "b.jpg" }
        val ledger = LegacyImageLedger()
        val failed = send(ledger, gw, listOf("a.jpg", "b.jpg"))
        assertTrue(failed.isFailure)
        assertEquals("A detached; B unknown, still queued", 1, gw.queued.size)
        assertEquals(1, ledger.held(rt).unknown)

        val text = send(ledger, gw, emptyList())
        assertTrue(text.exceptionOrNull() is LegacyImagesHeldException)
        assertEquals("no text carries B", emptyList<List<String>>(), gw.turns)

        // Once the runtime counts nothing queued (say it was restarted), the chat sends again.
        gw.queued.clear()
        assertTrue(send(ledger, gw, emptyList()).isSuccess)
        assertEquals(listOf(emptyList<String>()), gw.turns)
        assertTrue(ledger.held(rt).empty)
    }

    @Test fun aNewSendWithItsOwnPhotosStillRulesOutTheUnknownOne() = runBlocking {
        val gw = LegacyRuntime().apply { attachLost += "b.jpg" }
        val ledger = LegacyImageLedger()
        assertTrue(send(ledger, gw, listOf("b.jpg")).isFailure)
        // A new message with photo C: the runtime counts 2 (B unknown + C), more than C alone, so nothing goes (and the
        // failed send takes C back).
        gw.attachLost.clear()
        assertTrue(send(ledger, gw, listOf("c.jpg")).exceptionOrNull() is LegacyImagesHeldException)
        assertEquals(emptyList<List<String>>(), gw.turns)
        assertEquals(1, gw.queued.size)
        // B gone from the runtime: the next try takes C' alone.
        gw.queued.removeAll { it.endsWith("_b.jpg") }
        assertTrue(send(ledger, gw, listOf("c.jpg")).isSuccess)
        assertEquals(listOf("c.jpg"), names(gw.turns.single()))
        assertEquals(1, gw.turns.single().size)
    }

    @Test fun aHeldBusySubmitTakesItsPhotosBackSoTheRetryQueuesNoSecondCopy() = runBlocking {
        // Legacy refusals leave attached_images staged (methods_prompt.py `_unstage_refused_images` doc).
        val gw = LegacyRuntime().apply { submitFails = { throw GatewayRpcException("session busy", 4009) } }
        val ledger = LegacyImageLedger()
        assertTrue(send(ledger, gw, listOf("a.jpg")).isFailure)
        assertEquals(emptyList<String>(), gw.queued)
        gw.submitFails = null
        assertTrue(send(ledger, gw, listOf("a.jpg")).isSuccess)
        assertEquals(1, gw.turns.single().size)
    }

    @Test fun aSubmitNotSureItSentKeepsItsRulesAndTheNextTextCarriesNothing() = runBlocking {
        // The turn took A, then the answer was lost: the outbox holds it "not sure it sent" (no release, no resend).
        val gw = LegacyRuntime().apply { submitLost = true }
        val ledger = LegacyImageLedger()
        val unsure = send(ledger, gw, listOf("a.jpg"))
        assertEquals(QueuedPrompt.HOLD_UNCONFIRMED, OwnerRefusal.holdFor(unsure.exceptionOrNull(), submitted = true))
        assertEquals(1, ledger.held(rt).paths.size)
        val detachesBefore = gw.detachCalls
        assertEquals("not released while it may have gone", 0, detachesBefore)

        gw.submitLost = false
        assertTrue(send(ledger, gw, emptyList()).isSuccess)
        assertEquals(listOf(listOf("a.jpg"), emptyList()), gw.turns.map { names(it) })

        // And when that submit never reached the runtime, A is detached before the next text, not carried by it.
        val gw2 = LegacyRuntime().apply { submitFails = { timeout() } }
        val ledger2 = LegacyImageLedger()
        assertTrue(send(ledger2, gw2, listOf("a.jpg")).isFailure)
        assertEquals(1, gw2.queued.size)
        gw2.submitFails = null
        assertTrue(send(ledger2, gw2, emptyList()).isSuccess)
        assertEquals(listOf(emptyList<String>()), gw2.turns)
    }

    @Test fun aRowTheDiskCannotReadIsAPhotoOfUnknownPath() = runBlocking {
        val disk = object : LegacyImageDisk {
            var row: String? = "not json"
            override fun read(key: String) = row
            override fun write(key: String, value: String?) { row = value }
        }
        val ledger = LegacyImageLedger(disk)
        assertEquals(1, ledger.held(rt).unknown)
        val gw = LegacyRuntime().apply { queued += "/x/upload_9_z.jpg" }
        assertTrue(send(ledger, gw, emptyList()).exceptionOrNull() is LegacyImagesHeldException)
        gw.queued.clear()
        assertTrue(send(ledger, gw, emptyList()).isSuccess)
        assertEquals(null, disk.row)
    }

    @Test fun aDiskThatCannotRecordTheReceiptDoesNotFailADeliveredMessage() = runBlocking {
        val disk = object : LegacyImageDisk {
            val rows = HashMap<String, String>()
            var failRemove = false
            override fun read(key: String) = rows[key]
            override fun write(key: String, value: String?) {
                if (value == null) { check(!failRemove) { "disk full" }; rows.remove(key) } else rows[key] = value
            }
        }
        val gw = LegacyRuntime()
        val ledger = LegacyImageLedger(disk)
        val staged = PromptImages.staged(ledger.attach(rt) { gw.attach("a.jpg") }, "a.jpg")
        ledger.beforeSubmit(rt, setOf(staged.path)) { gw.detach(it) }
        gw.submit()
        disk.failRemove = true
        ledger.afterReceipt(rt) // must not throw
        disk.failRemove = false
        // The stale path is detached (a no-op on the runtime) before the next send, which goes.
        assertTrue(send(ledger, gw, emptyList()).isSuccess)
        assertEquals(listOf(listOf("a.jpg"), emptyList()), gw.turns.map { names(it) })
    }

    // ── wiring: the app takes exactly the path driven above ──────────────────────────────────────────────────────

    private fun src(rel: String): String = listOf(File("src/main/java/com/nousresearch/hermesmobile/$rel"),
        File("app/src/main/java/com/nousresearch/hermesmobile/$rel")).first { it.exists() }.readText()

    private fun body(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val end = source.indexOf("\n    }\n", start)
        assertTrue("unbalanced $signature", end > start)
        return source.substring(start, end)
    }

    @Test fun theRepositoryRoutesLegacyAttachesAndSubmitsThroughTheLedger() {
        val repo = src("data/HermesRepository.kt")
        val attach = body(repo, "suspend fun attachImageBytes(")
        assertTrue(attach.contains("if (gateway.canonicalWire) request() else legacyImages.attach(runtimeId, request)"))
        val submit = body(repo, "suspend fun submitPrompt(")
        val gate = submit.indexOf("legacyImages.beforeSubmit(runtimeId, images.mapTo(HashSet()) { it.path })")
        val wire = submit.indexOf("gateway.requestObject(\"prompt.submit\"")
        val receipt = submit.indexOf("legacyImages.afterReceipt(runtimeId)")
        assertTrue("gate before the submit, receipt after: $gate $wire $receipt", gate in 0 until wire && wire < receipt)
        assertTrue(submit.contains("val legacy = !gateway.canonicalWire"))
        val release = body(repo, "suspend fun releaseLegacyImages(")
        assertTrue(release.contains("if (gateway.canonicalWire) return"))
        assertTrue(release.contains("legacyImages.clear(runtimeId, emptySet())"))
        assertTrue(repo.contains("\"image.detach\""))
    }

    @Test fun theSendReleasesOnEveryFailureButNotSureItSent() {
        val vm = src("HermesViewModel.kt")
        val deliver = body(vm, "private suspend fun deliverEntry(")
        assertEquals(2, Regex("releaseLegacyImagesAfter\\(repo, chat, t, ").findAll(deliver).count())
        assertTrue(deliver.contains("releaseLegacyImagesAfter(repo, chat, t, submitted = false)"))
        // Maybe-gone from before the disk mark (a failure there takes nothing back; the next gate clears it), and the
        // disk mark stays right before prompt.submit (OwnerRefusalTest's outbox guard).
        assertTrue(deliver.indexOf("submitted = true") in 0 until deliver.indexOf("submitting()"))
        assertTrue(Regex("""submitting\(\)\s+repo\.submitPrompt\(""").containsMatchIn(deliver))
        val after = body(vm, "private suspend fun releaseLegacyImagesAfter(")
        assertTrue(after.contains("OwnerRefusal.holdFor(t, submitted) == QueuedPrompt.HOLD_UNCONFIRMED) return"))
        assertTrue(after.contains("runCatching { repo.releaseLegacyImages(chat.runtimeSessionId, chat.profile) }"))
        assertTrue(vm.contains("HermesRepository(working, rest, gateway, legacyImages)"))
        assertTrue(vm.contains("LegacyImageLedger(PrefsLegacyImageDisk(application))"))
    }
}
