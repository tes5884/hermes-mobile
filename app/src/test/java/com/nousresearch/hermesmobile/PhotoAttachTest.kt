package com.nousresearch.hermesmobile

import com.nousresearch.hermesmobile.data.CanonicalWire
import com.nousresearch.hermesmobile.data.PromptImages
import com.nousresearch.hermesmobile.data.StagedImage
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * A photo sent in a 1:1 chat reaches the model (t_717f80b0, Ezra and Penny, 2026-12-05).
 *
 * On the live gateway (session authority) `image.attach_bytes` only stages the bytes under the owner's cache/images;
 * the turn carries a photo only when `prompt.submit` names it in `attachments: [{path, mime}]`. vc102 sent the text
 * alone, so the photo was staged (ezra cache upload_k8jngt47.jpg, 20:23:18.38) and the turn ran without it (user row
 * "You see this photo?" at 20:23:18.47, no image). Replies below are the shapes the gateways answer:
 * canonical `gateway/session_images.py::_stage`, legacy `tui_gateway/methods_prompt.py::_attached_image_result`.
 */
class PhotoAttachTest {
    private val sid = "local-82ddb04094e0ae5be57f15c716cadf020dd3668b09a5994d416ad4fbcc0d40ca"
    private val path = "/home/u/.hermes/profiles/ezra/cache/images/upload_k8jngt47.jpg"

    private fun src(rel: String): String = listOf(File("src/main/java/com/nousresearch/hermesmobile/$rel"),
        File("app/src/main/java/com/nousresearch/hermesmobile/$rel")).first { it.exists() }.readText()

    /** A member function's text: from its signature to its closing brace at member indentation. */
    private fun body(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val end = source.indexOf("\n    }\n", start)
        assertTrue("unbalanced $signature", end > start)
        return source.substring(start, end)
    }

    @Test fun theCanonicalReplyIsTheStagedPathAndItsType() {
        val reply = JSONObject().put("attached", true).put("path", path).put("mime", "image/jpeg").put("name", "upload_k8jngt47.jpg")
            .put("count", 1).put("bytes", 1681756)
        assertEquals(StagedImage(path, "image/jpeg"), PromptImages.staged(reply, "PXL_1.jpg"))
    }

    @Test fun aLegacyReplyWithoutAMimeTakesItFromThePath() {
        val reply = JSONObject().put("attached", true).put("path", "/x/cache/images/upload_a.png").put("count", 1)
        assertEquals("image/png", PromptImages.staged(reply, "photo.jpg").mime)
    }

    @Test fun aPhotoTheGatewayDidNotTakeStopsTheSend() {
        for (reply in listOf(JSONObject().put("attached", false).put("message", "too big"), JSONObject().put("attached", true),
                             JSONObject().put("attached", true).put("path", JSONObject.NULL), JSONObject())) {
            try {
                PromptImages.staged(reply, "PXL_1.jpg")
                fail("sent without the photo: $reply")
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!.contains("PXL_1.jpg"))
                assertTrue(e.message!!.contains("not sent"))
            }
        }
    }

    @Test fun theSubmitNamesEveryStagedPhoto() {
        val list = PromptImages.attachmentsJson(listOf(StagedImage(path, "image/jpeg"), StagedImage("/c/b.png", "image/png")))
        assertEquals(2, list.length())
        assertEquals(setOf("path", "mime"), list.getJSONObject(0).keys().asSequence().toSet())
        assertEquals(path, list.getJSONObject(0).getString("path"))
        assertEquals("image/png", list.getJSONObject(1).getString("mime"))
    }

    /** The legacy wire refuses unknown keys, and its attach already queued the photo: there the key goes. */
    @Test fun theLegacyWireDropsAttachmentsOnlyFromTheSubmit() {
        val submit = JSONObject().put("session_id", sid).put("text", "You see this photo?")
            .put("attachments", JSONArray().put(JSONObject().put("path", path).put("mime", "image/jpeg")))
        val shaped = PromptImages.legacyShape("prompt.submit", submit)
        assertFalse(shaped.has("attachments"))
        assertEquals("You see this photo?", shaped.getString("text"))
        assertTrue("the caller's params are not changed", submit.has("attachments"))
        val plain = JSONObject().put("session_id", sid).put("text", "hi")
        assertSame(plain, PromptImages.legacyShape("prompt.submit", plain))
        val other = JSONObject().put("attachments", JSONArray())
        assertSame(other, PromptImages.legacyShape("groups.send", other))
    }

    /** The canonical wire carries them through to the owner unchanged. */
    @Test fun theCanonicalSubmitCarriesThePhotos() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val w = CanonicalWire(newId = { "id-1" })
        val send: suspend (String, JSONObject) -> Any? = { m, p ->
            calls += m to JSONObject(p.toString())
            if (m == "session.resume") JSONObject().put("session_id", sid).put("revision", 2).put("execution_generation", 2)
            else JSONObject().put("status", "queued").put("admission_id", "a1")
        }
        val attachments = PromptImages.attachmentsJson(listOf(StagedImage(path, "image/jpeg")))
        w.execute("prompt.submit", JSONObject().put("session_id", sid).put("profile", "ezra").put("text", "You see this photo?")
            .put("surface", "mobile").put("attachments", attachments), send)
        val submitted = calls.last { it.first == "prompt.submit" }.second
        assertEquals(attachments.toString(), submitted.getJSONArray("attachments").toString())
    }

    /** attach -> submit: every uploaded photo is named on the submit, on whichever wire. */
    @Test fun theSendPassesTheStagedPhotosToTheSubmit() {
        val vm = src("HermesViewModel.kt")
        val upload = body(vm, "private suspend fun uploadPrompt(")
        assertTrue(upload.contains("repo.attachImageBytes(chat.runtimeSessionId, chat.profile, item.name, bytes)"))
        assertTrue(upload.contains(".let { images += it;"))
        assertTrue(upload.contains("Triple(withBotMentionContext(wireText, chat.profile), shown, images)"))
        val deliver = body(vm, "private suspend fun deliverEntry(")
        assertTrue(deliver.contains("uploadPrompt(repo, chat, entry.text, entry.attachments, onUploaded)"))
        assertTrue(deliver.contains("images = images)"))
        // The uploads finish (or throw) before the entry is marked submitted: a failed photo is "not sent", kept, shown.
        assertTrue(deliver.indexOf("uploadPrompt(") < deliver.indexOf("submitting()"))

        val repo = src("data/HermesRepository.kt")
        val submit = body(repo, "suspend fun submitPrompt(")
        assertTrue(submit.contains("if (images.isNotEmpty()) params.put(\"attachments\", PromptImages.attachmentsJson(images))"))
        assertTrue(repo.contains("return PromptImages.staged(reply, filename)"))

        val client = src("data/HermesGatewayClient.kt")
        assertTrue(client.contains("else sendRequest(method, PromptImages.legacyShape(method, params), timeoutMs)"))
    }
}
