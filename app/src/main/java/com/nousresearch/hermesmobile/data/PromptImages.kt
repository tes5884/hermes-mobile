package com.nousresearch.hermesmobile.data

import org.json.JSONArray
import org.json.JSONObject

/** A photo the gateway holds for the next prompt: where `image.attach_bytes` staged it, and its type. */
data class StagedImage(val path: String, val mime: String)

/**
 * How a photo reaches the model (t_717f80b0).
 *
 * On the standalone dashboard's legacy wire, `image.attach_bytes` queues the image on the session and the next
 * `prompt.submit` takes it by itself. On a gateway-served backend (session authority) the same call only STAGES the
 * bytes: the turn carries the photo only when `prompt.submit` names it in `attachments: [{path, mime}]`, as Desktop
 * does. Without that the gateway runs the text alone and the photo is silently dropped (vc102 and before).
 */
object PromptImages {
    /** The image types the gateway admits on a turn (`gateway/session_ingress_media.py` `_ATTACHMENT_MIMES`). */
    private val MIMES = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp"
    )

    /** The most photos one turn takes (`_ATTACHMENT_LIMIT`). */
    const val MAX_PER_TURN = 10

    /**
     * Reads `image.attach_bytes`' reply (both wires name the staged `path`). A reply that did not attach, or names no
     * path, throws: the send stops before `prompt.submit` and says why, instead of going out without the photo.
     */
    fun staged(reply: JSONObject, name: String): StagedImage {
        val why = reply.optString("message").takeIf { it.isNotBlank() && it != "null" }
        val path = reply.optString("path").takeUnless { it == "null" }.orEmpty()
        if ((reply.has("attached") && !reply.optBoolean("attached", false)) || path.isBlank()) {
            error(why?.let { "Hermes did not take the photo $name ($it). The message was not sent." }
                ?: "Hermes did not take the photo $name. The message was not sent.")
        }
        val mime = reply.optString("mime").takeIf { it in MIMES.values }
            ?: MIMES[path.substringAfterLast('.', "").lowercase()]
            ?: MIMES[name.substringAfterLast('.', "").lowercase()]
            ?: "image/jpeg"
        return StagedImage(path, mime)
    }

    fun attachmentsJson(images: List<StagedImage>): JSONArray =
        JSONArray().also { a -> images.forEach { a.put(JSONObject().put("path", it.path).put("mime", it.mime)) } }

    /**
     * A request as the legacy wire takes it: its `prompt.submit` refuses unknown keys, and its `image.attach_bytes`
     * already queued the photos for the turn, so `attachments` is dropped there.
     */
    fun legacyShape(method: String, params: JSONObject): JSONObject {
        if (method != "prompt.submit" || !params.has("attachments")) return params
        return JSONObject(params.toString()).apply { remove("attachments") }
    }
}
