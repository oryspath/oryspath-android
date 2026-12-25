// Default drawing on Android: popup, bottom sheet and full screen in a Dialog; a banner as a view at the top of the
// activity that leaves the rest of the screen usable. Text is set as plain text only; images load from https only.
package com.oryspath.inapp

import android.app.Activity
import android.app.Dialog
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class ViewInAppPresenter : InAppPresenter {
    private val images = Executors.newFixedThreadPool(2)
    private val main by lazy { Handler(Looper.getMainLooper()) }

    override fun present(activity: Activity?, message: InAppMessage, done: (InAppEvent, InAppAction?) -> Unit) {
        val a = activity ?: return done(InAppEvent.CLOSED, null)
        var finished = false
        var close: () -> Unit = {}
        val end: (InAppEvent, InAppAction?) -> Unit = { ev, act -> if (!finished) { finished = true; close(); done(ev, act) } }

        val accent = try { Color.parseColor(message.accent) } catch (e: Exception) { Color.rgb(19, 41, 75) }
        val face = when (message.font) { "serif" -> Typeface.SERIF; "rounded" -> Typeface.create("sans-serif-medium", Typeface.NORMAL); else -> Typeface.DEFAULT }
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), a.resources.displayMetrics).toInt()
        val banner = message.layout == InAppLayout.BANNER

        val card = LinearLayout(a).apply {
            orientation = if (banner) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (banner) Gravity.CENTER_VERTICAL else Gravity.NO_GRAVITY
            setPadding(dp(20), dp(if (banner) 12 else 28), dp(if (banner) 44 else 20), dp(if (banner) 12 else 20))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = if (message.layout == InAppLayout.FULL) 0f else dp(16).toFloat()
            }
            elevation = dp(8).toFloat()
        }
        val words = if (banner) LinearLayout(a).apply { orientation = LinearLayout.VERTICAL } else card

        fun text(t: String, size: Float, bold: Boolean, centered: Boolean, color: Int = Color.rgb(26, 29, 36)) = TextView(a).apply {
            text = t // plain text only
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            typeface = Typeface.create(face, if (bold) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(color)
            gravity = if (centered) Gravity.CENTER_HORIZONTAL else Gravity.START
            setPadding(0, 0, 0, dp(if (banner) 0 else 8))
        }

        for (b in message.blocks) {
            val v: View = when (b) {
                is InAppBlock.Heading -> text(b.text, if (banner) 15f else 20f, true, b.centered).apply { if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true }
                is InAppBlock.Text -> text(b.text, if (banner) 14f else 15f, false, b.centered)
                is InAppBlock.Offer -> text(if (b.terms.isEmpty()) b.text else "${b.text}\n${b.terms}", 15f, true, false, accent).apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = GradientDrawable().apply { setStroke(dp(1), accent); cornerRadius = dp(10).toFloat() }
                }
                is InAppBlock.Spacer -> View(a).apply { minimumHeight = dp(b.heightDp) }
                InAppBlock.Divider -> View(a).apply { setBackgroundColor(Color.rgb(229, 231, 235)); minimumHeight = dp(1) }
                is InAppBlock.Image -> ImageView(a).apply {
                    adjustViewBounds = true
                    contentDescription = b.alt
                    importantForAccessibility = if (b.alt.isEmpty()) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    if (banner) layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(10) }
                    else maxHeight = dp(220)
                    if (b.src.startsWith("https://", ignoreCase = true)) {
                        val iv = this
                        images.execute {
                            try {
                                val c = URL(b.src).openConnection() as HttpURLConnection
                                c.connectTimeout = 10000; c.readTimeout = 10000
                                val bmp = c.inputStream.use { BitmapFactory.decodeStream(it) }
                                c.disconnect()
                                if (bmp != null) main.post { iv.setImageBitmap(bmp) }
                            } catch (e: Exception) { /* no image */ }
                        }
                    }
                }
            }
            if (banner && b is InAppBlock.Image) card.addView(v) else words.addView(v)
        }
        if (banner) card.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (message.buttons.isNotEmpty()) {
            val row = LinearLayout(a).apply { orientation = if (banner) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
            message.buttons.forEachIndexed { i, act ->
                row.addView(Button(a).apply {
                    text = act.label
                    isAllCaps = false
                    typeface = Typeface.create(face, Typeface.BOLD)
                    if (act is InAppAction.Dismiss) { setBackgroundColor(Color.TRANSPARENT); setTextColor(Color.rgb(68, 68, 68)) }
                    else {
                        background = GradientDrawable().apply { setColor(if (i == 0) accent else Color.rgb(91, 100, 117)); cornerRadius = dp(10).toFloat() }
                        setTextColor(Color.WHITE)
                    }
                    setOnClickListener { if (act is InAppAction.Dismiss) end(InAppEvent.CLOSED, null) else end(InAppEvent.CLICKED, act) }
                }, LinearLayout.LayoutParams(if (banner) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(if (banner) 0 else 8); marginStart = dp(if (banner) 6 else 0) })
            }
            card.addView(row)
        }

        val holder = FrameLayout(a)
        val scroll = if (banner) null else ScrollView(a).apply { isFillViewport = message.layout == InAppLayout.FULL; addView(card) }
        holder.addView(scroll ?: card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        holder.addView(TextView(a).apply {
            text = "×"; setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f); gravity = Gravity.CENTER
            contentDescription = "Close"
            setOnClickListener { end(InAppEvent.CLOSED, null) }
        }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END))

        if (banner) {
            val root = a.window.decorView as? ViewGroup ?: return done(InAppEvent.CLOSED, null)
            val top = a.resources.getIdentifier("status_bar_height", "dimen", "android").let { if (it > 0) a.resources.getDimensionPixelSize(it) else 0 }
            root.addView(holder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { setMargins(dp(10), top + dp(8), dp(10), 0) })
            close = { root.removeView(holder) }
        } else {
            val d = Dialog(a)
            d.requestWindowFeature(Window.FEATURE_NO_TITLE)
            d.setContentView(holder)
            d.setCanceledOnTouchOutside(message.layout != InAppLayout.FULL)
            d.setOnCancelListener { end(InAppEvent.CLOSED, null) }
            d.window?.let { w ->
                w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                when (message.layout) {
                    InAppLayout.CARD -> { w.setGravity(Gravity.BOTTOM); w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
                    InAppLayout.FULL -> w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    else -> w.setLayout((a.resources.displayMetrics.widthPixels - dp(32)).coerceAtMost(dp(420)), ViewGroup.LayoutParams.WRAP_CONTENT)
                }
            }
            close = { try { d.dismiss() } catch (e: Exception) { /* activity gone */ } }
            d.show()
        }
        message.dismissAfterSec?.let { s -> main.postDelayed({ end(InAppEvent.CLOSED, null) }, (s * 1000).toLong()) }
    }
}
