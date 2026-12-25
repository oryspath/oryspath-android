// Campaigns (ORY-120 PR 6): the same campaign pages as the web SDK, for the signed-in user.
//   OryspathInApp.shared.campaigns { list -> ... }                         // campaigns this user can see
//   OryspathInApp.shared.showCampaign(activity, "CMP-1001")                // full screen
//   container.addView(OryspathInApp.shared.campaignView(context, "CMP-1001"))  // inside the app's own screen
// The server decides everything: who may join, progress, ranking, prizes. A play sends a new random key each time,
// so a retry never draws twice. Quiz answers are checked on the server; the SDK never sees the right ones.
package com.oryspath.inapp

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

data class Campaign(
    val id: String,
    val type: String,               // mission, leaderboard, referral, collect, game
    val test: Boolean,
    val headline: String,
    val subline: String,
    val cta: String,
    val points: List<String>,
    val rulesUrl: String?,
    val rulesText: String,
    val startAtMs: Long?,
    val endAtMs: Long?,
    val me: Me,
    val board: Board?,
    val referral: Referral?,
    val collect: Collect?,
    val game: Game?,
) {
    data class Me(val status: String, val progress: Double?, val target: Double?, val deadlineMs: Long?, val score: Double?, val rank: Int?, val blocked: String?)
    data class BoardRow(val rank: Int, val name: String, val score: Double?, val you: Boolean)
    data class Board(val final: Boolean, val minScore: Double, val top: List<BoardRow>, val prizes: List<IntRange>)
    data class Referral(val code: String?, val days: Int, val cap: Int, val pending: Int, val qualified: Int, val rewarded: Int)
    data class Card(val label: String, val count: Int, val chancePct: Double)
    data class Collect(val cards: List<Card>, val have: Int, val of: Int, val cardsLeft: Int, val complete: Boolean)
    data class Prize(val label: String, val chancePct: Double?)
    data class Question(val q: String, val options: List<String>)
    data class Game(val kind: String, val playsLeft: Int, val playsLeftTotal: Int, val prizes: List<Prize>, val quiz: List<Question>, val streak: Int?, val checkedInToday: Boolean)
}

data class CampaignPlayResult(val status: String, val prizeLabel: String?, val streak: Int?) {
    /** Words for the user, the same as the web SDK. */
    val message: String get() = when {
        status == "won" || status == "prize" -> prizeLabel?.let { "You won: $it" } ?: "You won!"
        status == "empty" -> "All prizes are gone."
        status == "pending" -> "We are checking your play. Look again in a moment."
        streak != null -> "Checked in. Streak: $streak"
        else -> "No prize this time."
    }
}

data class CampaignError(val code: String, val status: Int) {
    /** Words for the user, never a raw code. */
    val message: String get() = SAY[code] ?: if (status == 429) "Too many tries. Wait a minute and try again." else "Something went wrong. Please try again."
    companion object {
        private val SAY = mapOf(
            "join_first" to "Join the campaign first.", "no_plays_left" to "No plays left.", "come_back_tomorrow" to "No plays left today. Come back tomorrow.",
            "ended" to "This campaign has ended.", "not_eligible" to "This campaign is not open to your account.", "paused" to "This campaign is paused.",
            "not_found" to "This campaign is not available.", "not_playing" to "You cannot play this campaign right now.",
            "signed_out" to "Sign in to see this campaign.",
        )
    }
}

/** A result for the app: either a value or an error with words for the user. */
sealed class CampaignResult<out T> {
    data class Ok<T>(val value: T) : CampaignResult<T>()
    data class Failed(val error: CampaignError) : CampaignResult<Nothing>()
}

internal object CampaignDecode {
    private val ID = Regex("^[A-Za-z0-9._-]{1,64}$")
    private val KINDS = setOf("spin", "scratch", "giftbox", "quiz", "checkin")

    fun validId(id: String) = ID.matches(id)
    private fun s(o: JSONObject, k: String, max: Int) = Decode.str(o, k, max)
    private fun num(o: JSONObject, k: String): Double? = if (o.has(k) && !o.isNull(k)) (o.opt(k) as? Number)?.toDouble() else null
    private fun int(o: JSONObject, k: String): Int? = num(o, k)?.toInt()
    private fun bool(o: JSONObject, k: String) = o.opt(k) == true
    private fun <T> rows(a: JSONArray?, max: Int, f: (JSONObject) -> T?): List<T> {
        if (a == null) return emptyList()
        val out = ArrayList<T>()
        for (i in 0 until minOf(a.length(), max)) { val o = a.optJSONObject(i) ?: continue; f(o)?.let { out.add(it) } }
        return out
    }
    private fun strings(a: JSONArray?, max: Int, len: Int): List<String> {
        if (a == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until minOf(a.length(), max)) { val v = a.opt(i) as? String ?: continue; val t = if (v.length > len) v.substring(0, len) else v; if (t.isNotEmpty()) out.add(t) }
        return out
    }

    fun campaign(o: JSONObject): Campaign? {
        val id = s(o, "id", 64)
        if (!validId(id)) return null
        val m = o.optJSONObject("me") ?: JSONObject()
        val me = Campaign.Me(s(m, "status", 20), num(m, "progress"), num(m, "target"), Decode.date(s(m, "deadline", 40)), num(m, "score"), int(m, "rank"),
            s(m, "blocked", 30).ifEmpty { null })
        val board = o.optJSONObject("board")?.let { b ->
            Campaign.Board(bool(b, "final"), num(b, "minScore") ?: 0.0,
                rows(b.optJSONArray("top"), 50) { r -> int(r, "rank")?.let { Campaign.BoardRow(it, s(r, "name", 60), num(r, "score"), bool(r, "you")) } },
                rows(b.optJSONArray("prizes"), 20) { p -> val f = int(p, "from"); val t = int(p, "to"); if (f != null && t != null && f >= 1 && t >= f) f..t else null })
        }
        val referral = o.optJSONObject("referral")?.let { r ->
            val f = r.optJSONObject("friends") ?: JSONObject()
            Campaign.Referral(s(r, "code", 40).ifEmpty { null }, int(r, "days") ?: 0, int(r, "cap") ?: 0, int(f, "pending") ?: 0, int(f, "qualified") ?: 0, int(f, "rewarded") ?: 0)
        }
        val collect = o.optJSONObject("collect")?.let { c ->
            val cards = rows(c.optJSONArray("cards"), 40) { k -> Campaign.Card(s(k, "label", 60), int(k, "count") ?: 0, num(k, "chancePct") ?: 0.0) }
            Campaign.Collect(cards, int(c, "have") ?: 0, int(c, "of") ?: cards.size, int(c, "cardsLeft") ?: 0, bool(c, "complete"))
        }
        val game = o.optJSONObject("game")?.takeIf { s(it, "kind", 20) in KINDS }?.let { g ->
            Campaign.Game(s(g, "kind", 20), int(g, "playsLeft") ?: 0, int(g, "playsLeftTotal") ?: 0,
                rows(g.optJSONArray("prizes"), 20) { p -> Campaign.Prize(s(p, "label", 60), num(p, "chancePct")) },
                rows(g.optJSONArray("quiz"), 10) { q -> val text = s(q, "q", 200); val opts = strings(q.optJSONArray("options"), 6, 120); if (text.isEmpty() || opts.size < 2) null else Campaign.Question(text, opts) },
                int(g, "streak"), bool(g, "checkedInToday"))
        }
        val rules = s(o, "rulesUrl", 2000)
        return Campaign(
            id = id, type = s(o, "type", 20), test = bool(o, "test"),
            headline = s(o, "headline", 160), subline = s(o, "subline", 600), cta = s(o, "cta", 40),
            points = strings(o.optJSONArray("points"), 12, 300),
            rulesUrl = Decode.https(rules), rulesText = s(o, "rulesText", 4000),
            startAtMs = Decode.date(s(o, "startAt", 40)), endAtMs = Decode.date(s(o, "endAt", 40)),
            me = me, board = board, referral = referral, collect = collect, game = game,
        )
    }

    fun campaigns(json: String): List<Campaign>? = try { rows(JSONObject(json).optJSONArray("campaigns"), 50, ::campaign) } catch (e: Exception) { null }

    fun play(json: String): Pair<CampaignPlayResult, Campaign?>? = try {
        val o = JSONObject(json)
        val r = o.optJSONObject("result") ?: JSONObject().put("status", "pending")
        val prize = r.optJSONObject("prize")?.let { s(it, "label", 60) }?.ifEmpty { null }
        CampaignPlayResult(s(r, "status", 20), prize, int(r, "streak")) to o.optJSONObject("campaign")?.let(::campaign)
    } catch (e: Exception) { null }

    fun error(status: Int, json: String?): CampaignError {
        val code = try { json?.let { s(JSONObject(it), "error", 40) } ?: "" } catch (e: Exception) { "" }
        return CampaignError(code, status)
    }

    private val rng = SecureRandom()
    private const val ABC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    /** A new random key for every play. */
    fun playKey(): String = buildString { repeat(32) { append(ABC[rng.nextInt(ABC.length)]) } }
}

// ---------- calls ----------

private fun OryspathInApp.campaignCall(path: String, extra: JSONObject, done: (Int, String?) -> Unit) {
    val u = uid
    val h = hash
    if (key.isEmpty() || u == null || h == null) { runMain(Runnable { done(-1, null) }); return }
    val body = JSONObject().put("k", key).put("uid", u).put("h", h)
    java.util.Locale.getDefault().toLanguageTag().takeIf { it.length <= 7 }?.let { body.put("lang", it) }
    val keys = extra.keys()
    while (keys.hasNext()) { val k = keys.next(); body.put(k, extra.get(k)) }
    transport.post("$host/$path", body.toString()) { status, text -> runMain(Runnable { done(status, text) }) }
}

/** The campaigns this user can see now (empty when not identified). Runs on the main thread. */
fun OryspathInApp.campaigns(done: (List<Campaign>) -> Unit) =
    campaignCall("api/v1/inapp/campaigns", JSONObject()) { status, text -> done(if (status == 200 && text != null) CampaignDecode.campaigns(text) ?: emptyList() else emptyList()) }

/** One campaign by ID, or an error with words for the user. */
fun OryspathInApp.campaign(id: String, done: (CampaignResult<Campaign>) -> Unit) =
    campaignCall("api/v1/inapp/campaigns", JSONObject()) { status, text ->
        when {
            status == -1 -> done(CampaignResult.Failed(CampaignError("signed_out", 0)))
            status != 200 || text == null -> done(CampaignResult.Failed(CampaignDecode.error(status, text)))
            else -> {
                val c = CampaignDecode.campaigns(text)?.firstOrNull { it.id == id }
                done(if (c != null) CampaignResult.Ok(c) else CampaignResult.Failed(CampaignError("not_found", 404)))
            }
        }
    }

/** Joins a campaign that asks the user to join. */
fun OryspathInApp.joinCampaign(id: String, done: (CampaignResult<Campaign>) -> Unit) =
    campaignCall("api/v1/inapp/campaigns/join", JSONObject().put("id", id)) { status, text ->
        val c = if (status == 200 && text != null) try { CampaignDecode.campaign(JSONObject(text)) } catch (e: Exception) { null } else null
        done(when {
            status == -1 -> CampaignResult.Failed(CampaignError("signed_out", 0))
            c != null -> CampaignResult.Ok(c)
            else -> CampaignResult.Failed(CampaignDecode.error(status, text))
        })
    }

/** Plays a mini-game once (spin, scratch, gift box, quiz with the chosen option per question, check-in). */
@JvmOverloads
fun OryspathInApp.playCampaign(id: String, answers: List<Int>? = null, done: (CampaignResult<Pair<CampaignPlayResult, Campaign?>>) -> Unit) {
    val extra = JSONObject().put("id", id).put("key", CampaignDecode.playKey())
    if (answers != null) extra.put("answers", JSONArray(answers))
    campaignCall("api/v1/inapp/campaigns/play", extra) { status, text ->
        val r = if (status == 200 && text != null) CampaignDecode.play(text) else null
        done(when {
            status == -1 -> CampaignResult.Failed(CampaignError("signed_out", 0))
            r != null -> CampaignResult.Ok(r)
            else -> CampaignResult.Failed(CampaignDecode.error(status, text))
        })
    }
}
