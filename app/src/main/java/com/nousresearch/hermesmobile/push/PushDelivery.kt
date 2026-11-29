package com.nousresearch.hermesmobile.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.*
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.nousresearch.hermesmobile.MainActivity
import com.nousresearch.hermesmobile.R
import com.nousresearch.hermesmobile.data.GatewayConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object PushDelivery {
    /** Runs [block] up to [attempts] times, pausing [pauseMs] between failures; null if all fail. */
    fun <T> fetchWithRetry(attempts: Int = 3, pauseMs: Long = 600, block: () -> T): T? {
        repeat(attempts) { i ->
            runCatching { block() }.getOrNull()?.let { return it }
            if (i < attempts - 1) Thread.sleep(pauseMs)
        }
        return null
    }

    // v2: Android locks a channel's sound once created, so the bundled double tone needs a new ID.
    const val CHANNEL = "hermes_push_v2"
    private const val OLD_CHANNEL = "hermes_updates"
    fun configured(context: Context) = FirebaseRuntime.configured(context)
    fun permitted(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    private const val PREFS = "hermes_push_prefs"
    private const val ONLY_PHONE_TURNS = "only_phone_turns"
    private const val PHONE_TURNS = "phone_turns"
    // Long enough for a long agent turn; a claim left by a turn that never ended expires on its own.
    private const val PHONE_TURN_TTL_MS = 24 * 60 * 60 * 1000L

    /** The user's choice: notify only answers to prompts sent from this phone (default), or every finished turn. */
    fun onlyPhoneTurns(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ONLY_PHONE_TURNS, true)

    fun setOnlyPhoneTurns(context: Context, only: Boolean) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ONLY_PHONE_TURNS, only).apply()

    private const val QUIET_BOTS = "quiet_bots"

    /** Bot details → Notifications: [profile] on [connection] rings only when it needs the user ([PushQuiet]). Off by default. */
    fun quietBot(context: Context, connection: String, profile: String): Boolean =
        PushQuiet.key(connection, profile) in context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(QUIET_BOTS, emptySet()).orEmpty()

    fun setQuietBot(context: Context, connection: String, profile: String, quiet: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = PushQuiet.key(connection, profile)
        val next = prefs.getStringSet(QUIET_BOTS, emptySet()).orEmpty().toMutableSet().apply { if (quiet) add(key) else remove(key) }
        prefs.edit().putStringSet(QUIET_BOTS, next).apply()
    }

    /** A prompt sent from this phone started a turn in [sessionId]: its answer may notify. */
    fun claimTurn(context: Context, sessionId: String) = editTurns(context) { claims, _ ->
        if (sessionId.isNotBlank()) claims[sessionId] = claims[sessionId].orEmpty() + System.currentTimeMillis()
    }

    /** A claimed turn of [sessionId] will send no notice (stopped, never sent, or a steer): its claim is spent. */
    fun releaseTurn(context: Context, sessionId: String) = editTurns(context) { claims, _ ->
        claims[sessionId]?.let { claims[sessionId] = it.drop(1) }
    }

    /**
     * Drops every claim of [sessionId]: its chat was opened or refreshed while no turn runs there, so a claim left by a
     * turn that ended without a notice (interrupted server-side) must not make a later Desktop turn ring. Cheap when
     * there is nothing to remove: the stored JSON is only rewritten when it names the chat.
     */
    fun clearTurns(context: Context, sessionId: String) {
        if (sessionId.isBlank()) return
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PHONE_TURNS, null) ?: return
        if (!stored.contains(sessionId)) return
        editTurns(context) { claims, _ -> claims.remove(sessionId) }
    }

    /**
     * Whether the turn notice [eventId] rings: always, unless the user chose phone-only and no prompt sent from
     * here is waiting for an answer in that chat. Decided once per event, since the inbox can hand it over again.
     */
    private fun turnNotifies(context: Context, eventId: String, sessionId: String): Boolean {
        var notifies = true
        editTurns(context) { claims, decided ->
            notifies = decided[eventId] ?: run {
                val claim = claims[sessionId].orEmpty()
                if (claim.isNotEmpty()) claims[sessionId] = claim.drop(1)
                // No chat named: nothing to tell where it started, so it rings.
                (claim.isNotEmpty() || sessionId.isBlank() || !onlyPhoneTurns(context)).also { decided[eventId] = it }
            }
        }
        return notifies
    }

    private fun editTurns(context: Context, change: (MutableMap<String, List<Long>>, MutableMap<String, Boolean>) -> Unit) =
        synchronized(this) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored = runCatching { JSONObject(prefs.getString(PHONE_TURNS, null) ?: "{}") }.getOrDefault(JSONObject())
            val fresh = System.currentTimeMillis() - PHONE_TURN_TTL_MS
            val claims = mutableMapOf<String, List<Long>>()
            stored.optJSONObject("claims")?.let { json ->
                json.keys().forEach { key ->
                    val times = json.optJSONArray(key) ?: return@forEach
                    claims[key] = (0 until times.length()).map { times.optLong(it) }.filter { it > fresh }
                }
            }
            val decided = linkedMapOf<String, Boolean>()
            stored.optJSONObject("decided")?.let { json -> json.keys().forEach { decided[it] = json.optBoolean(it) } }
            change(claims, decided)
            val out = JSONObject()
                .put("claims", JSONObject().also { json -> claims.filterValues { it.isNotEmpty() }.forEach { (k, v) -> json.put(k, org.json.JSONArray(v)) } })
                .put("decided", JSONObject().also { json -> decided.entries.toList().takeLast(200).forEach { (k, v) -> json.put(k, v) } })
            prefs.edit().putString(PHONE_TURNS, out.toString()).apply()
        }

    /** Title and text for an event fetched from the inbox, localizing the plugin's generic notices. */
    fun presentation(context: Context, event: JSONObject): Pair<String, String> {
        val type = event.optString("event_type")
        val title = CronWrapper.title(event.optString("title").ifBlank { "Hermes" }, event.optString("profile"))
        val rawBody = CronWrapper.strip(event.optString("body"))
        // A file notice shows its caption (or the file's name), never the server path.
        val files = PushMedia.paths(rawBody)
        val body = if (files.isEmpty()) rawBody else PushMedia.text(rawBody).ifBlank { PushMedia.name(files.first()) }
        return when (type) {
            // Plugin 0.5.3+: title = the chat, body = "…to continue: <what the action does>".
            "approval_required" -> {
                val detail = body.substringAfter("continue: ", "").trim()
                val heading = context.getString(R.string.a25_approval_title)
                (if (title == "Hermes") heading else "$heading · $title") to
                    (context.getString(R.string.a25_approval_body) + if (detail.isNotBlank()) "\n$detail" else "")
            }
            "test" -> "Hermes" to context.getString(R.string.a25_test_body)
            "reminder" -> (if (title == "Hermes reminder") context.getString(R.string.a25_reminder_title) else title) to body
            "turn_failed" -> title to body.replace("The task failed or needs your attention.", context.getString(R.string.a25_turn_failed)).trim()
            "turn_completed" -> title to (if (body == "Your response is ready.") context.getString(R.string.a25_turn_ready) else body)
            else -> title to body
        }
    }

    /**
     * Posts (or updates, same tag) the notice for [eventId]. Without [event] — the push only carries the ID and the
     * content could not be fetched yet — it is generic. With it, the real title and text appear in the shade, and
     * on the lock screen too unless the user turned that off. Returns false when nothing was posted.
     */
    fun show(context: Context, eventId: String, event: JSONObject? = null, merged: MergedFile? = null, owner: PushAccount? = null): Boolean {
        if (!permitted(context)) return false
        // The user is looking at that very chat (or talking to it on a call): the answer is already on screen.
        val session = event?.optString("session_id").orEmpty()
        if (session.isNotBlank() && AppPresence.isShowing(session)) return false
        val nm = context.getSystemService(NotificationManager::class.java)
        // Old shared channel carried the default sound; AppUpdates recreates its own when needed.
        if (nm.getNotificationChannel(OLD_CHANNEL) != null) nm.deleteNotificationChannel(OLD_CHANNEL)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.push_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(android.net.Uri.parse("android.resource://${context.packageName}/${R.raw.hermes_tone_double}"),
                android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        })
        if (nm.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) return false
        val intent = Intent(context, MainActivity::class.java).setAction("hermes.notification")
            .putExtra("event_id", eventId).setData(android.net.Uri.parse("hermes-notification:$eventId"))
        val tap = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val generic = context.getString(R.string.push_generic)
        // Nous blue, Hermes Desktop's accent (HermesTokens.NousBlue).
        val accent = 0xFF0053FD.toInt()
        val publicVersion = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_hermes).setColor(accent)
            .setContentTitle("Hermes").setContentText(generic).build()
        // The small icon is the monochrome Hermes head: Android draws it as the badge on the bot's photo.
        val builder = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_hermes).setColor(accent)
            .setContentIntent(tap).setAutoCancel(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        val profile = event?.optString("profile").orEmpty().ifBlank { owner?.profile.orEmpty() }
        val connection = event?.optString("connection").orEmpty().ifBlank { owner?.connection.orEmpty() }
        // The bot that sent it, as a conversation: its photo is the notice's main image (Android 11+ via the shortcut).
        val bot = if (profile.isNotBlank() && connection.isNotBlank()) PushPeople.bot(context, connection, profile) else null
        val shortcut = bot?.let { PushPeople.publish(context, connection, profile, it) }
        if (profile.isNotBlank()) {
            // One Android group per bot (not one "Hermes" stack).
            builder.setGroup(PushGrouping.groupKey(connection, profile)).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            // Below Android 11, or when the shortcut could not be published, the photo rides as the large icon.
            if (PushConversation.needsLargeIcon(android.os.Build.VERSION.SDK_INT, shortcut)) {
                builder.setLargeIcon(if (connection.isNotBlank()) PushPeople.icon(context, connection, profile, 128)
                    else PushGrouping.roundAvatar(null, profile))
            }
        }
        if (shortcut != null) builder.setShortcutId(shortcut).setLocusId(androidx.core.content.LocusIdCompat(shortcut))
        // Which chat this notice is about, so opening that chat in the app clears it (PushClear).
        builder.addExtras(android.os.Bundle().apply {
            putString(PushClear.EXTRA_SESSION, event?.optString("session_id").orEmpty())
            putString(PushClear.EXTRA_CONNECTION, connection)
            putString(PushClear.EXTRA_PROFILE, profile)
            putString(PushClear.EXTRA_TYPE, event?.optString("event_type").orEmpty())
        })
        if (merged != null) {
            // The file that followed this text: an action button that downloads and opens it.
            val fileIntent = Intent(context, MainActivity::class.java).setAction("hermes.notification")
                .putExtra("event_id", merged.eventId).setData(android.net.Uri.parse("hermes-notification:${merged.eventId}"))
            builder.addAction(0, PushGrouping.fileLabel(merged.name),
                PendingIntent.getActivity(context, 1, fileIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        val (title, text) = if (event == null) "Hermes" to generic else presentation(context, event).let { (t, b) -> t to b.ifBlank { generic } }
        val created = event?.let { (it.optDouble("created_at", 0.0) * 1000).toLong().takeIf { ms -> ms > 0 } } ?: System.currentTimeMillis()
        builder.setContentTitle(bot?.name ?: title).setContentText(text)
            .setWhen(created).setShowWhen(true)
            // Android's own lock-screen setting decides: full content, or this generic public version.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
        if (bot != null) {
            // A one-message conversation from the bot; a routine's or channel's name or "Approval needed" heads it.
            val heading = if (event == null) null else PushConversation.heading(title, bot.name.toString(), profile)
            builder.setStyle(NotificationCompat.MessagingStyle(PushPeople.me(context))
                .addMessage(NotificationCompat.MessagingStyle.Message(PushPeople.text(heading, text), created, bot)))
        } else {
            builder.setContentTitle(title).setStyle(NotificationCompat.BigTextStyle().bigText(text))
        }
        nm.notify(eventId, 0, builder.build())
        if (profile.isNotBlank()) postSummary(context, nm, profile, connection, accent)
        return true
    }

    /** A file that arrived right after a text from the same bot, shown as an action on that text's notice. */
    class MergedFile(val eventId: String, val name: String)

    private const val LAST_TEXT = "last_text"
    /** The text-merge slot of one bot on one server (two servers' "ezra" never merge into each other). */
    private fun lastTextKey(event: JSONObject) =
        LAST_TEXT + ":" + PushGrouping.conversationKey(event.optString("connection"), event.optString("profile"))
    private fun rememberText(context: Context, event: JSONObject) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(lastTextKey(event), JSONObject().put("at", System.currentTimeMillis()).put("event", event).toString()).apply()
    }

    /**
     * A file-only notice from a bot whose text notice is still in the shade (and under 10 s old) joins that notice as
     * an action button. Returns true when merged, so the file gets no row of its own.
     */
    private fun mergeIntoText(context: Context, nm: NotificationManager, event: JSONObject, files: List<String>): Boolean {
        val saved = runCatching { JSONObject(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(lastTextKey(event), null) ?: return false) }.getOrNull() ?: return false
        val text = saved.optJSONObject("event") ?: return false
        val textId = text.optString("event_id")
        val fileBot = PushGrouping.conversationKey(event.optString("connection"), event.optString("profile"))
        val textBot = PushGrouping.conversationKey(text.optString("connection"), text.optString("profile"))
        if (event.optString("profile").isBlank() || !PushGrouping.shouldMerge(textBot, saved.optLong("at"), fileBot, System.currentTimeMillis())) return false
        if (nm.activeNotifications.none { it.tag == textId }) return false
        return show(context, textId, text, MergedFile(event.optString("event_id"), PushMedia.name(files.first())))
    }

    /** Re-counts a bot's group summary after some of its notices were cleared (silent: the summary never alerts). */
    fun refreshSummary(context: Context, profile: String, connection: String) {
        if (!permitted(context)) return
        postSummary(context, context.getSystemService(NotificationManager::class.java), profile, connection, 0xFF0053FD.toInt())
    }

    private fun postSummary(context: Context, nm: NotificationManager, profile: String, connection: String, accent: Int) {
        val key = PushGrouping.groupKey(connection, profile)
        val count = nm.activeNotifications.count { it.notification.group == key && it.tag != PushGrouping.summaryTag(connection, profile) }
        if (count < 1) return
        // Opens that bot's chat (MainActivity routes ACTION_OPEN_BOT); before vc87 the action named no screen.
        val open = Intent(context, MainActivity::class.java).setAction(PushConversation.ACTION_OPEN_BOT)
            .putExtra(PushConversation.EXTRA_CONNECTION, connection).putExtra(PushConversation.EXTRA_PROFILE, profile)
            .setData(android.net.Uri.parse("hermes-bot:${PushConversation.shortcutId(connection, profile)}"))
        val summary = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_hermes).setColor(accent)
            .setContentTitle(PushConversation.botName(profile, PushAvatars.savedLabel(context, connection, profile)))
            .setContentText(PushGrouping.summaryText(profile, count))
            .setGroup(key).setGroupSummary(true).setAutoCancel(true).setOnlyAlertOnce(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setContentIntent(PendingIntent.getActivity(context, 2, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build()
        nm.notify(PushGrouping.summaryTag(connection, profile), 0, summary)
    }
    /** Removes a notice from the shade and the inbox: the server withdrew it. */
    fun withdraw(context: Context, eventId: String) {
        context.getSystemService(NotificationManager::class.java).cancel(eventId, 0)
        runCatching { PushStore(context).forget(eventId) }
    }

    /**
     * What to do with an event fetched from the inbox. Returns true when the server can mark it delivered.
     * - `approval_resolved`: the approval was answered (Desktop, Telegram, the app) or timed out → withdraw its notice.
     * - already acknowledged or expired: the server withdrew it → remove any generic notice still showing.
     * - anything else: store it and show it.
     */
    fun handle(context: Context, account: PushAccount, event: JSONObject): Boolean {
        val id = event.getString("event_id")
        if (event.optString("event_type") == "approval_resolved") {
            event.optString("source_id").takeIf { it.isNotBlank() }?.let { withdraw(context, it) }
            return true
        }
        if (event.optString("state") in setOf("expired", "acked") || event.optDouble("expires_at") * 1000 <= System.currentTimeMillis()) {
            withdraw(context, id)
            return false
        }
        // The profile is known from the account; the inbox event may not carry it (tap routing and the title use it).
        event.put("profile", account.profile).put("connection", account.connection)
        PushStore(context).received(account, event)
        // A turn started elsewhere (Desktop, the CLI…) stays in the inbox without ringing: whoever started it is there.
        if (event.optString("event_type") in setOf("turn_completed", "turn_failed") &&
            !turnNotifies(context, id, event.optString("session_id"))) {
            context.getSystemService(NotificationManager::class.java).cancel(id, 0)
            return true
        }
        // "Only when <bot> needs you" (Bot details): the rest of that bot's events stay in the inbox without ringing.
        // After the turn rule, so a phone turn's claim is still used up by its own answer.
        if (!PushQuiet.rings(event.optString("event_type"), quietBot(context, account.connection, account.profile))) {
            context.getSystemService(NotificationManager::class.java).cancel(id, 0)
            return true
        }
        val files = PushMedia.paths(event.optString("body"))
        val nm = context.getSystemService(NotificationManager::class.java)
        if (files.isNotEmpty() && PushMedia.text(CronWrapper.strip(event.optString("body"))).isBlank() && permitted(context) &&
            mergeIntoText(context, nm, event, files)) {
            nm.cancel(id, 0)   // drop the generic placeholder, if one was posted before the fetch
            return true
        }
        // Replaces the generic notice (same tag) with the real content.
        val shown = show(context, id, event)
        if (shown && files.isEmpty() && event.optString("profile").isNotBlank()) rememberText(context, event)
        return shown || event.optString("session_id").let { it.isNotBlank() && AppPresence.isShowing(it) }
    }

    fun schedule(context: Context, eventId: String? = null) {
        if (!configured(context) || runCatching { PushStore(context).accounts().isEmpty() }.getOrDefault(true)) return
        val request = OneTimeWorkRequestBuilder<PushSyncWorker>()
            .setInputData(workDataOf("event_id" to eventId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork("hermes-push-${eventId ?: "sync"}", ExistingWorkPolicy.KEEP, request)
    }
}

class HermesMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) { PushDelivery.schedule(this) }
    override fun onMessageReceived(message: RemoteMessage) {
        val id = message.data["event_id"] ?: return
        if (message.data["protocol_version"] != "1" || !id.matches(Regex("[A-Za-z0-9-]{1,64}"))) return
        val device = message.data["device_id"] ?: return
        val validConnections = GatewayConfigStore(this).snapshot().connections.map { it.id }.toSet()
        val account = runCatching { PushStore(this).accounts().firstOrNull { it.device == device && it.connection in validConnections } }.getOrNull() ?: return
        // FCM only carried the ID: fetch the content from the user's server now (briefly; it may need a VPN).
        // Retry up to 3 times (~15 s total) so a cold/dozing VPN still yields real text on the first notification.
        val event = PushDelivery.fetchWithRetry { PushClient.call(account, "event.get", JSONObject().put("event_id", id), fast = true) }
        if (event != null) {
            if (PushDelivery.handle(this, account, event)) runCatching { PushClient.call(account, "event.ack", JSONObject().put("event_id", id), fast = true) }
            return
        }
        // Persist only the known owner before notifying. An offline tap must open
        // that profile's inbox, even when private event details are still deferred.
        PushStore(this).received(account, JSONObject().put("event_id", id).put("title", "Hermes")
            .put("body", getString(R.string.push_generic)).put("state", "pending"), overwrite = false)
        // The owner is known from the device id, so even the placeholder shows the bot's photo.
        PushDelivery.show(this, id, owner = account)
        PushDelivery.schedule(this, id)
    }
}

class PushSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        val store = PushStore(context)
        var retry = false
        val configs = GatewayConfigStore(context).snapshot().connections.map { it.id }.toSet()
        val token = runCatching {
            check(FirebaseRuntime.ensureInitialized(context))
            FirebaseRuntime.fcmToken(15)
        }.getOrNull()
        for (account in store.accounts().filter { it.connection in configs }) {
            try {
                if (token != null) PushClient.call(account, "device.token.update", JSONObject().put("push_token", token))
                val id = inputData.getString("event_id")
                val events = if (id != null) listOf(PushClient.call(account, "event.get", JSONObject().put("event_id", id)))
                    else PushClient.call(account, "events.pending", JSONObject().put("limit", 10)).getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
                if (id == null && events.size >= 10 && PushDelivery.permitted(context)) retry = true
                for (event in events) {
                    if (PushDelivery.handle(context, account, event)) {
                        PushClient.call(account, "event.ack", JSONObject().put("event_id", event.getString("event_id")))
                    }
                }
            } catch (e: PushRpcException) {
                if (e.code != "event_not_found" && !e.code.startsWith("HTTP 4") && e.code !in setOf("device_revoked", "device_auth_failed", "device_not_found")) retry = true
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; retry = true }
        }
        if (retry && runAttemptCount < 5) Result.retry() else Result.success()
    }
}

/**
 * Which chat is on screen, so no notice for it is posted while the user reads that very chat: a finished turn's answer
 * is in front of him, and an approval's card is there to tap (t_72896471, Tzvi 2026-11-29: the heads-up beside the card
 * felt doubled). The event is still acknowledged ([PushDelivery.handle]), so the server stops retrying.
 */
object AppPresence {
    /** A Hermes screen is started: false in the background and with the screen off (onStop). */
    @Volatile var foreground: Boolean = false
    @Volatile var openSessionId: String? = null
    /** The chat a live voice call is talking to (stored and runtime ids): its answers are being spoken, screen on or off. */
    @Volatile var callSessions: Set<String> = emptySet()
    fun isShowing(sessionId: String): Boolean = onScreen(foreground, openSessionId, callSessions, sessionId)

    /**
     * Pure rule: [session] is being watched when the app is in front with that very chat open, or a call talks to it.
     * Another chat or screen open, the app in the background or the screen off: it is not, and the notice shows.
     */
    fun onScreen(foreground: Boolean, open: String?, calls: Set<String>, session: String): Boolean =
        session.isNotBlank() && ((foreground && open == session) || session in calls)
}

/** No-agent cron deliveries arrive as "Hermes reminder" with a "Cronjob Response: <job> (job_id: …)" header line. */
object CronWrapper {
    private val header = Regex("""^\s*Cronjob Response:[^\n]*\(job_id:[^\n]*\)[ \t]*(\r?\n)*""")
    fun strip(body: String): String = header.replaceFirst(body, "")
    /** The generic reminder title becomes the bot's name; any other title is kept. */
    fun title(title: String, profile: String): String =
        if (title == "Hermes reminder" && profile.isNotBlank()) profile.replaceFirstChar { it.uppercase() } else title
}
