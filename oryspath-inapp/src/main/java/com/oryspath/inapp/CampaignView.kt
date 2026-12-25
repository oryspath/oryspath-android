// Campaign page on Android (ORY-120 PR 6). Draws what the server sends: text as plain text only, no WebView, no HTML.
// Full screen in a Dialog with a close button (showCampaign) or as a view inside the app's own screen (campaignView).
package com.oryspath.inapp

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date

/** A campaign page to put inside the app's own screen. Null when the user is not identified or the ID is not valid. */
@JvmOverloads
fun OryspathInApp.campaignView(context: Context, id: String, accent: String? = null): View? {
    if (uid == null || hash == null || !CampaignDecode.validId(id)) { log("campaigns need identify() with a userHash first"); return null }
    return CampaignView(context, this, id, CampaignView.color(accent), null)
}

/** Shows a campaign full screen, with a close button. Returns false when it cannot. */
@JvmOverloads
fun OryspathInApp.showCampaign(activity: Activity, id: String, accent: String? = null): Boolean {
    if (uid == null || hash == null || !CampaignDecode.validId(id)) { log("campaigns need identify() with a userHash first"); return false }
    val d = Dialog(activity, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
    d.requestWindowFeature(Window.FEATURE_NO_TITLE)
    val page = CampaignView(activity, this, id, CampaignView.color(accent)) { try { d.dismiss() } catch (e: Exception) { /* activity gone */ } }
    d.setContentView(page)
    d.setOnDismissListener { page.stop() }
    d.window?.let { w ->
        w.setBackgroundDrawable(ColorDrawable(Color.WHITE))
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
    d.show()
    return true
}

class CampaignView internal constructor(
    context: Context,
    private val sdk: OryspathInApp,
    private val campaignId: String,
    private val accent: Int,
    private val onClose: (() -> Unit)?,
) : FrameLayout(context) {
    companion object {
        internal fun color(hex: String?): Int =
            if (hex != null && Regex("^#[0-9a-fA-F]{6}$").matches(hex)) Color.parseColor(hex) else Color.rgb(19, 41, 75)
        private val BLOCKED = mapOf("full" to "All rewards are given out.", "full_today" to "Today's rewards are given out. Come back tomorrow.",
            "not_eligible" to "Your account is not eligible for the reward.", "unavailable" to "The reward is not available right now.", "waiting" to "The reward is waiting for budget.")
        private val VERB = mapOf("spin" to "Spin", "scratch" to "Scratch", "giftbox" to "Open the gift", "quiz" to "Send answers", "checkin" to "Check in")
    }

    private val main = Handler(Looper.getMainLooper())
    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var c: Campaign? = null
    private var err: String? = null
    private var note: String? = null
    private var noteBad = false
    private var busy = false
    private var stopped = false
    private val answers = HashMap<Int, Int>()
    private var stage: TextView? = null
    private var spin: Runnable? = null

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    init {
        setBackgroundColor(Color.WHITE)
        val scroll = ScrollView(context)
        list.setPadding(dp(20), dp(if (onClose != null) 56 else 16), dp(20), dp(32))
        scroll.addView(list, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (onClose != null) {
            addView(TextView(context).apply {
                text = "×"; setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f); gravity = Gravity.CENTER; setTextColor(Color.rgb(51, 51, 51))
                contentDescription = "Close"
                background = GradientDrawable().apply { setColor(Color.argb(15, 0, 0, 0)); cornerRadius = dp(18).toFloat() }
                setOnClickListener { stop(); onClose.invoke() }
            }, LayoutParams(dp(36), dp(36), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(10), dp(10), 0) })
        }
        draw()
        load()
    }

    internal fun stop() { stopped = true; spin?.let { main.removeCallbacks(it) }; spin = null }
    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

    // ---------- data ----------

    private fun load() = sdk.campaign(campaignId) { r ->
        if (stopped) return@campaign
        when (r) { is CampaignResult.Ok -> { c = r.value; err = null }; is CampaignResult.Failed -> { c = null; err = r.error.message } }
        draw()
    }

    private fun join() {
        busy = true; draw()
        sdk.joinCampaign(campaignId) { r ->
            if (stopped) return@joinCampaign
            busy = false
            when (r) { is CampaignResult.Ok -> { c = r.value; say("You are in.", false) }; is CampaignResult.Failed -> say(r.error.message, true) }
            draw()
        }
    }

    private fun play(g: Campaign.Game) {
        if (busy) return
        var picked: List<Int>? = null
        if (g.kind == "quiz") {
            val all = g.quiz.indices.mapNotNull { answers[it] }
            if (all.size < g.quiz.size) { say("Answer every question first.", true); draw(); return }
            picked = all
        }
        busy = true; note = null; draw()
        val started = System.currentTimeMillis()
        val labels = g.prizes.map { it.label }
        val reduce = android.provider.Settings.Global.getFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        if (g.kind == "spin" && labels.isNotEmpty() && !reduce) {
            var i = 0
            val r = object : Runnable { override fun run() { stage?.text = labels[i++ % labels.size]; main.postDelayed(this, 90) } }
            spin = r; main.post(r)
        } else stage?.text = when (g.kind) { "giftbox" -> "Opening..."; "scratch" -> "Scratching..."; else -> "One moment..." }
        sdk.playCampaign(campaignId, picked) { r ->
            val wait = if (spin == null) 0L else maxOf(0L, 1400L - (System.currentTimeMillis() - started))
            main.postDelayed({
                if (stopped) return@postDelayed
                spin?.let { main.removeCallbacks(it) }; spin = null
                busy = false
                when (r) {
                    is CampaignResult.Ok -> { r.value.second?.let { c = it }; say(r.value.first.message, false); draw() }
                    is CampaignResult.Failed -> { say(r.error.message, true); draw(); load() } // plays left, joined or ended may have changed
                }
            }, wait)
        }
    }

    private fun say(s: String, bad: Boolean) { note = s; noteBad = bad; announceForAccessibility(s) }

    // ---------- drawing (plain text only) ----------

    private fun text(t: String, size: Float = 15f, bold: Boolean = false, color: Int = Color.rgb(26, 29, 36)) = TextView(context).apply {
        text = t // plain text only
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        setTextColor(color)
        setPadding(0, dp(4), 0, dp(4))
    }
    private fun muted(t: String) = text(t, 13f, color = Color.rgb(91, 100, 117))
    private fun heading(t: String) = text(t, 15f, true).apply { setPadding(0, dp(14), 0, dp(4)); if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true }
    private fun box(t: String, bad: Boolean) = text(t, color = if (bad) Color.rgb(138, 28, 28) else Color.rgb(26, 29, 36)).apply {
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply { setColor(if (bad) Color.rgb(253, 236, 236) else Color.rgb(244, 246, 251)); cornerRadius = dp(10).toFloat() }
    }
    private fun button(t: String, ghost: Boolean = false, enabled: Boolean = true, action: () -> Unit) = Button(context).apply {
        text = t; isAllCaps = false; typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); if (ghost) { setColor(Color.TRANSPARENT); setStroke(dp(1), accent) } else setColor(accent) }
        setTextColor(if (ghost) accent else Color.WHITE)
        isEnabled = enabled; alpha = if (enabled) 1f else 0.5f
        setOnClickListener { action() }
    }
    private fun add(v: View, topDp: Int = 0) = list.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(topDp) })
    private fun day(ms: Long?) = ms?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) } ?: ""
    private fun fmt(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else String.format(java.util.Locale.US, "%.2f", v)

    private fun draw() {
        list.removeAllViews()
        val c = c ?: run { add(err?.let { box(it, true) } ?: text("Loading...")); return }
        val now = System.currentTimeMillis()
        val ended = c.endAtMs?.let { it <= now } ?: false
        val notYet = c.startAtMs?.let { it > now } ?: false
        if (c.test) add(text("Test mode", 12f, true, Color.rgb(122, 90, 0)))
        add(text(c.headline.ifEmpty { "Campaign" }, 22f, true).apply { if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true })
        if (c.subline.isNotEmpty()) add(text(c.subline))
        add(muted(if (notYet) "Starts ${day(c.startAtMs)}, ends ${day(c.endAtMs)}" else if (ended) "Ended ${day(c.endAtMs)}" else "Ends ${day(c.endAtMs)}"))
        note?.let { add(box(it, noteBad), 8) }
        if (c.me.status == "invited") add(button(c.cta.ifEmpty { "Join" }, enabled = !busy && !ended) { join() }, 8)
        else if (c.me.status == "done") add(box("Completed. Well done!", false), 8)
        c.me.blocked?.let { BLOCKED[it] }?.let { add(box(it, false), 8) }

        val target = c.me.target
        if (c.type == "mission" && target != null && target > 0) {
            add(heading("Your progress"))
            add(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000; progress = (((c.me.progress ?: 0.0) / target).coerceIn(0.0, 1.0) * 1000).toInt()
                progressTintList = android.content.res.ColorStateList.valueOf(accent)
            })
            add(muted("${fmt(c.me.progress ?: 0.0)} of ${fmt(target)}" + (c.me.deadlineMs?.let { ", by ${day(it)}" } ?: "")))
        }
        c.board?.let { drawBoard(it, c.me) }
        c.referral?.let { drawReferral(it) }
        c.collect?.let { drawCollect(it) }
        c.game?.let { drawGame(it, c.me.status == "joined" && !ended && !notYet) }
        if (c.points.isNotEmpty()) { add(heading("How it works")); c.points.forEach { add(text("• $it")) } }
        val url = c.rulesUrl
        if (url != null) add(button("Official rules", ghost = true) { open(url) }, 12)
        else if (c.rulesText.isNotEmpty()) { add(heading("Official rules")); add(muted(c.rulesText)) }
    }

    private fun open(url: String) {
        try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
        catch (e: Exception) { /* no browser */ }
    }

    private fun drawBoard(b: Campaign.Board, me: Campaign.Me) {
        add(heading(if (b.final) "Final ranking" else "Ranking"))
        if (me.rank != null) add(text("You are number ${me.rank}" + (me.score?.let { ", with ${fmt(it)} points" } ?: "") + "."))
        else if (me.score != null) add(muted("Your points: ${fmt(me.score)}" + (if (b.minScore > 0) " (rank from ${fmt(b.minScore)})" else "")))
        if (b.top.isEmpty()) add(muted("No one is ranked yet."))
        for (r in b.top) add(text("#${r.rank}  ${if (r.you) "${r.name} (you)" else r.name}" + (r.score?.let { "  ${fmt(it)}" } ?: ""), bold = r.you))
        if (b.prizes.isNotEmpty()) add(muted("Prizes for ranks " + b.prizes.joinToString(", ") { if (it.first == it.last) "#${it.first}" else "#${it.first}-${it.last}" } + "."))
    }

    private fun drawReferral(r: Campaign.Referral) {
        add(heading("Invite friends"))
        val code = r.code
        if (code != null) {
            add(text(code, 20f, true).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) })
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(button("Copy", ghost = true) {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("Code", code))
                say("Code copied.", false); draw()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            row.addView(button("Share") {
                try { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, "Join with my code $code") }, null).apply { if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }) }
                catch (e: Exception) { /* nothing to share with */ }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            add(row, 4)
            add(muted("Friends sign up with your code and qualify within ${r.days} days. Up to ${r.cap} friends count."))
        }
        add(text("${r.qualified} qualified, ${r.pending} pending, ${r.rewarded} rewarded"))
    }

    private fun drawCollect(cl: Campaign.Collect) {
        add(heading("Your cards: ${cl.have} of ${cl.of}"))
        for (k in cl.cards) add(text("${if (k.count > 0) "✓" else "○"} ${k.label}: x${k.count}, ${fmt(k.chancePct)}% chance", bold = k.count > 0))
        add(muted(if (cl.complete) "Set complete." else "${cl.cardsLeft} more cards can come your way."))
    }

    private fun drawGame(g: Campaign.Game, canPlay: Boolean) {
        add(heading(if (g.kind == "checkin") "Daily check-in" else "Play"))
        if (g.kind == "checkin") add(text("Streak: ${g.streak ?: 0}" + if (g.checkedInToday) " (checked in today)" else ""))
        for (p in g.prizes) add(text("• ${p.label}" + (p.chancePct?.let { " (${fmt(it)}% chance)" } ?: "")))
        stage = null
        if (g.kind != "quiz" && g.kind != "checkin") {
            val s = text(when (g.kind) { "scratch" -> "Scratch to see"; "giftbox" -> "A gift is waiting"; else -> "Ready" }, 18f, true).apply {
                gravity = Gravity.CENTER; minHeight = dp(72)
                background = GradientDrawable().apply { setColor(Color.rgb(244, 246, 251)); cornerRadius = dp(14).toFloat() }
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            stage = s
            add(s, 8)
        }
        if (g.kind == "quiz") {
            g.quiz.forEachIndexed { qi, q ->
                add(text(q.q, bold = true), 8)
                q.options.forEachIndexed { oi, o ->
                    val picked = answers[qi] == oi
                    add(button((if (picked) "◉ " else "○ ") + o, ghost = !picked) { answers[qi] = oi; draw() }, 4)
                }
            }
        }
        val left = g.playsLeft
        add(button(VERB[g.kind] ?: "Play", enabled = canPlay && !busy && left > 0 && !(g.kind == "checkin" && g.checkedInToday)) { play(g) }, 8)
        add(muted(if (left > 0) "$left ${if (left == 1) "play" else "plays"} left" + (if (g.playsLeftTotal != left) " today, ${g.playsLeftTotal} in all" else "")
            else "No plays left" + (if (g.playsLeftTotal > 0) " today" else "") + "."))
    }
}
