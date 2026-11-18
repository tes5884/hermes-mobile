package com.nousresearch.hermesmobile.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the Routines tab remembers on this phone ([RoutineFeed.Local]): cards seen (the tab's dot), "Got it", the
 * budget answers sent from a card, and the texts the tab sent (so they don't count as a reply typed in the chat).
 * Bounded: only the newest few hundred keys are kept; cards older than yesterday never come back anyway.
 */
class RoutineStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): RoutineFeed.Local = runCatching { decode(prefs.getString(KEY, null)) }.getOrDefault(RoutineFeed.Local())

    fun save(local: RoutineFeed.Local) {
        prefs.edit().putString(KEY, encode(local)).apply()
    }

    companion object {
        private const val PREFS = "routines"
        private const val KEY = "local.v1"
        const val MAX_KEYS = 400
        const val MAX_SENT = 50

        fun encode(local: RoutineFeed.Local): String = JSONObject().apply {
            put("seen", JSONArray(local.seen.toList().takeLast(MAX_KEYS)))
            put("dismissed", JSONArray(local.dismissed.toList().takeLast(MAX_KEYS)))
            put("sent", JSONArray(local.sent.toList().takeLast(MAX_SENT)))
            put("hidden", JSONArray(local.hidden.toList().takeLast(MAX_KEYS)))
            put("answered", JSONObject().apply {
                local.answered.entries.toList().takeLast(MAX_KEYS).forEach { (key, picks) ->
                    put(key, JSONObject().apply { picks.forEach { (n, v) -> put(n.toString(), v) } })
                }
            })
        }.toString()

        fun decode(raw: String?): RoutineFeed.Local {
            if (raw.isNullOrBlank()) return RoutineFeed.Local()
            val o = JSONObject(raw)
            fun strings(name: String): Set<String> {
                val a = o.optJSONArray(name) ?: return emptySet()
                return LinkedHashSet((0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotEmpty) })
            }
            val answered = linkedMapOf<String, Map<Int, String>>()
            o.optJSONObject("answered")?.let { a ->
                a.keys().forEach { key ->
                    val picks = a.optJSONObject(key) ?: return@forEach
                    answered[key] = picks.keys().asSequence().mapNotNull { n -> n.toIntOrNull()?.let { it to picks.optString(n) } }.toMap()
                }
            }
            return RoutineFeed.Local(strings("seen"), strings("dismissed"), answered, strings("sent"), strings("hidden"))
        }
    }
}
