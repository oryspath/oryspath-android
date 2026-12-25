// The in-app message JSON, version 1 (built on the server by src/data/inapp.ts). New fields are only ever added, so
// unknown fields are ignored and unknown block or button types are skipped instead of failing the whole message.
// Every address is checked again here: images https only, links http(s) only, screens and numbers safe characters.
package com.oryspath.inapp

import org.json.JSONArray
import org.json.JSONObject

enum class InAppLayout { MODAL, CARD, BANNER, FULL }
enum class InAppFrequency { ONCE, SESSION, DAY }
enum class TriggerOn { OPEN, DELAY, EXIT, EVENT }

data class InAppTrigger(val on: TriggerOn, val seconds: Int? = null, val event: String? = null)

sealed class InAppBlock {
    data class Image(val src: String, val alt: String) : InAppBlock()
    data class Heading(val text: String, val centered: Boolean) : InAppBlock()
    data class Text(val text: String, val centered: Boolean) : InAppBlock()
    data class Offer(val text: String, val terms: String) : InAppBlock()
    data class Spacer(val heightDp: Int) : InAppBlock()
    object Divider : InAppBlock()
}

sealed class InAppAction {
    abstract val id: String
    abstract val label: String
    data class Url(override val id: String, override val label: String, val url: String) : InAppAction()
    data class DeepLink(override val id: String, override val label: String, val screen: String, val params: String?, val fallback: String?) : InAppAction()
    data class Copy(override val id: String, override val label: String, val value: String) : InAppAction()
    data class Call(override val id: String, override val label: String, val number: String) : InAppAction()
    data class Dismiss(override val id: String, override val label: String) : InAppAction()
}

data class InAppMessage(
    val id: String,
    val layout: InAppLayout,
    val title: String,
    val body: String,
    val blocks: List<InAppBlock>,
    val buttons: List<InAppAction>,
    val accent: String,
    val font: String?,
    val trigger: InAppTrigger,
    val frequency: InAppFrequency,
    val dismissAfterSec: Double?,
    val expiresAtMs: Long?,
    val shows: Int,
    val lastShownAtMs: Long?,
)

data class FetchResult(val messages: List<InAppMessage>, val perSession: Int)

internal object Decode {
    private val SCREEN = Regex("^[A-Za-z0-9_\\-/]{1,60}$")
    private val PARAMS = Regex("^[A-Za-z0-9_=&%.\\-~:@|]{1,200}$")
    private val NUMBER = Regex("^[+0-9]{1,20}$")
    private val HEX = Regex("^#[0-9a-fA-F]{6}$")

    fun str(o: JSONObject, k: String, max: Int = 2000): String {
        if (!o.has(k) || o.isNull(k)) return ""
        val v = o.opt(k) as? String ?: return ""
        return if (v.length > max) v.substring(0, max) else v
    }

    fun https(s: String): String? = if (Regex("^https://[^\\s\"'<>]+$", RegexOption.IGNORE_CASE).matches(s)) s else null
    fun web(s: String): String? = if (Regex("^https?://[^\\s\"'<>]+$", RegexOption.IGNORE_CASE).matches(s)) s else null

    /** ISO 8601 in UTC ("2026-12-08T10:00:00.000Z" or without the fraction), as epoch milliseconds. */
    fun date(s: String): Long? {
        val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,3}))?Z$").find(s) ?: return null
        val (y, mo, d, h, mi, se) = m.destructured
        val ms = m.groupValues[7].padEnd(3, '0').ifEmpty { "000" }.toLong()
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(y.toInt(), mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt(), se.toInt())
        return cal.timeInMillis + ms
    }

    fun block(o: JSONObject): InAppBlock? {
        val centered = str(o, "align") == "center"
        return when (str(o, "type")) {
            "image" -> https(str(o, "src"))?.let { InAppBlock.Image(it, str(o, "alt", 160)) }
            "heading" -> str(o, "text", 120).takeIf { it.isNotEmpty() }?.let { InAppBlock.Heading(it, centered) }
            "text" -> str(o, "text", 600).takeIf { it.isNotEmpty() }?.let { InAppBlock.Text(it, centered) }
            "offer" -> str(o, "text", 160).takeIf { it.isNotEmpty() }?.let { InAppBlock.Offer(it, str(o, "terms", 400)) }
            "spacer" -> InAppBlock.Spacer(o.optDouble("height", 16.0).toInt().coerceIn(4, 80))
            "divider" -> InAppBlock.Divider
            else -> null
        }
    }

    fun action(o: JSONObject): InAppAction? {
        val id = str(o, "id", 64)
        val label = str(o, "label", 40)
        return when (str(o, "type")) {
            "dismiss" -> InAppAction.Dismiss(id, label.ifEmpty { "Close" })
            "url" -> if (label.isEmpty()) null else web(str(o, "url"))?.let { InAppAction.Url(id, label, it) }
            "deeplink" -> {
                val screen = str(o, "screen", 60)
                if (label.isEmpty() || !SCREEN.matches(screen)) null
                else InAppAction.DeepLink(id, label, screen, str(o, "params", 200).takeIf { PARAMS.matches(it) }, web(str(o, "url")))
            }
            "copy" -> str(o, "value", 80).takeIf { label.isNotEmpty() && it.isNotEmpty() }?.let { InAppAction.Copy(id, label, it) }
            "call" -> str(o, "value", 20).takeIf { label.isNotEmpty() && NUMBER.matches(it) }?.let { InAppAction.Call(id, label, it) }
            else -> null
        }
    }

    private fun <T> list(a: JSONArray?, max: Int, f: (JSONObject) -> T?): List<T> {
        if (a == null) return emptyList()
        val out = ArrayList<T>()
        for (i in 0 until minOf(a.length(), max)) { val o = a.optJSONObject(i) ?: continue; f(o)?.let { out.add(it) } }
        return out
    }

    fun message(o: JSONObject): InAppMessage? {
        if (o.optInt("v", 0) != 1) return null
        val id = str(o, "id", 64)
        if (!id.startsWith("msg_")) return null
        val t = o.optJSONObject("trigger")
        val on = when (t?.let { str(it, "on") }) { "delay" -> TriggerOn.DELAY; "exit" -> TriggerOn.EXIT; "event" -> TriggerOn.EVENT; else -> TriggerOn.OPEN }
        val trigger = InAppTrigger(on, t?.takeIf { it.has("seconds") }?.optInt("seconds"), t?.let { str(it, "event", 64) }?.takeIf { it.isNotEmpty() })
        val accent = str(o, "accent", 7)
        val font = str(o, "font").takeIf { it == "serif" || it == "rounded" }
        return InAppMessage(
            id = id,
            layout = when (str(o, "layout")) { "card" -> InAppLayout.CARD; "banner" -> InAppLayout.BANNER; "full" -> InAppLayout.FULL; else -> InAppLayout.MODAL },
            title = str(o, "title", 120), body = str(o, "body", 600),
            blocks = list(o.optJSONArray("blocks"), 12, ::block),
            buttons = list(o.optJSONArray("buttons"), 2, ::action),
            accent = if (HEX.matches(accent)) accent else "#13294b",
            font = font, trigger = trigger,
            frequency = when (str(o, "frequency")) { "session" -> InAppFrequency.SESSION; "day" -> InAppFrequency.DAY; else -> InAppFrequency.ONCE },
            dismissAfterSec = if (o.has("dismissAfter") && !o.isNull("dismissAfter")) o.optDouble("dismissAfter").coerceIn(1.0, 120.0) else null,
            expiresAtMs = date(str(o, "expiresAt")),
            shows = o.optInt("shows", 0),
            lastShownAtMs = date(str(o, "lastShownAt")),
        )
    }

    /** The answer of POST /api/v1/inapp/messages. */
    fun response(json: String): FetchResult? = try {
        val o = JSONObject(json)
        FetchResult(list(o.optJSONArray("messages"), 20, ::message), o.optInt("perSession", 1).coerceIn(1, 5))
    } catch (e: Exception) { null }
}
