// ORY-157: events wait on the phone until they reach Oryspath.
// Kept in the SDK's own SharedPreferences file. At most 1,000 events; the oldest go first when full. Events older
// than 7 days are dropped, and events from before sign-in after 24 hours. Each event keeps the user it belongs to
// and a messageId made when it was tracked, so a retry is stored once by the server. The user hash is never stored.
package com.oryspath.inapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Small key-value storage. Memory in tests, SharedPreferences in an app. */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

internal class MemoryStore : KeyValueStore {
    private val m = HashMap<String, String>()
    override fun get(key: String) = m[key]
    override fun put(key: String, value: String?) { if (value == null) m.remove(key) else m[key] = value }
}

internal class PrefsStore(context: Context) : KeyValueStore {
    private val p = context.getSharedPreferences("oryspath_sdk", Context.MODE_PRIVATE)
    override fun get(key: String): String? = p.getString(key, null)
    override fun put(key: String, value: String?) { p.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply() }
}

internal data class QueuedEvent(val id: String, var uid: String?, val at: Long, val json: String)

internal class EventQueue(private val store: KeyValueStore) {
    companion object {
        const val MAX_EVENTS = 1000
        const val MAX_AGE = 7 * 86_400_000L
        const val MAX_ANONYMOUS_AGE = 86_400_000L
        const val PER_REQUEST = 50
    }

    val events = ArrayList<QueuedEvent>()

    init { load() }

    private fun load() {
        events.clear()
        val raw = store.get("events") ?: return
        try {
            val a = JSONArray(raw)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                events.add(QueuedEvent(o.getString("id"), if (o.isNull("uid")) null else o.getString("uid"), o.getLong("at"), o.getString("json")))
            }
        } catch (e: Exception) { events.clear() }
    }

    private fun save() {
        val a = JSONArray()
        for (e in events) a.put(JSONObject().put("id", e.id).put("uid", e.uid ?: JSONObject.NULL).put("at", e.at).put("json", e.json))
        store.put("events", a.toString())
    }

    fun add(e: QueuedEvent, now: Long) { events.add(e); prune(now); save() }

    fun prune(now: Long) {
        events.removeAll { now - it.at > (if (it.uid == null) MAX_ANONYMOUS_AGE else MAX_AGE) }
        while (events.size > MAX_EVENTS) events.removeAt(0)
    }

    /** Sign-in: events tracked before it belong to this user. */
    fun claim(uid: String) { var changed = false; for (e in events) if (e.uid == null) { e.uid = uid; changed = true }; if (changed) save() }

    fun next(uid: String): List<QueuedEvent> = events.filter { it.uid == uid }.take(PER_REQUEST)
    fun count(uid: String?): Int = events.count { it.uid == uid }
    fun remove(ids: Set<String>) { events.removeAll { it.id in ids }; save() }
    fun removeIf(f: (QueuedEvent) -> Boolean) { events.removeAll(f); save() }
}

/** Builds the messages the API takes. */
internal object Message {
    private fun iso(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    fun make(type: String, fields: JSONObject, at: Long, id: String = UUID.randomUUID().toString()): QueuedEvent? {
        fields.put("type", type).put("timestamp", iso().format(Date(at))).put("messageId", id)
        val json = fields.toString()
        if (json.length > 16_000) return null
        return QueuedEvent(id, null, at, json)
    }

    /** Keeps only values JSON can carry; Dates become ISO text. */
    fun clean(v: Map<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, x) in v) value(x)?.let { o.put(k, it) }
        return o
    }

    private fun value(x: Any?): Any? = when (x) {
        null -> null
        is String, is Boolean, is Int, is Long -> x
        is Double -> if (x.isFinite()) x else null
        is Float -> if (x.isFinite()) x.toDouble() else null
        is Number -> x.toDouble().takeIf { it.isFinite() }
        is Date -> iso().format(x)
        is Map<*, *> -> clean(x.entries.filter { it.key is String }.associate { it.key as String to it.value })
        is Iterable<*> -> JSONArray().also { a -> x.forEach { i -> value(i)?.let { a.put(it) } } }
        else -> null
    }
}
