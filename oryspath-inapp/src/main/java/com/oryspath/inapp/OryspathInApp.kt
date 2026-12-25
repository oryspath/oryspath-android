// Entry point. Usage (see README.md):
//   Oryspath.shared.configure(application, browserKey = "ory_pk_...", deepLinkScheme = "myapp")
//   Oryspath.shared.identify(userId, userHashFromYourServer, mapOf("plan" to "pro"))
//   Oryspath.shared.track("cart_viewed", mapOf("items" to 3))   // sent to Oryspath, and fires "after an event" messages
//   Oryspath.shared.setPushToken(fcmToken)
//   Oryspath.shared.reset()                                     // on sign-out
// The user hash is hex HMAC-SHA256 of the user ID with the workspace's in-app key (ory_ih_...), made on your server.
// Never put the in-app key in the app. The browser key alone reads nothing.
package com.oryspath.inapp

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Sends requests. Replaceable in tests. `done` may run on any thread. */
interface InAppTransport {
    fun post(url: String, body: String, done: (status: Int, body: String?) -> Unit)
}

internal class HttpTransport : InAppTransport {
    private val pool = Executors.newSingleThreadExecutor()
    override fun post(url: String, body: String, done: (Int, String?) -> Unit) {
        pool.execute {
            var c: HttpURLConnection? = null
            try {
                c = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 15000; readTimeout = 15000; doOutput = true; useCaches = false
                    // Plain text, the same as the web SDK; the server reads the JSON inside.
                    setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                }
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }
                done(code, text)
            } catch (e: Exception) {
                done(0, null)
            } finally { c?.disconnect() }
        }
    }
}

enum class InAppEvent(val wire: String) { SHOWN("shown"), CLICKED("clicked"), CLOSED("closed") }

/** Draws a message. The default is `ViewInAppPresenter`; apps may give their own. Call `done` once. */
interface InAppPresenter {
    /** True when it draws on an activity; the SDK then waits until one is in front. */
    val needsActivity: Boolean get() = true
    fun present(activity: Activity?, message: InAppMessage, done: (InAppEvent, InAppAction?) -> Unit)
}

/** The SDK's main object. `Oryspath` and `OryspathInApp` are the same class. */
typealias Oryspath = OryspathInApp

class OryspathInApp internal constructor(
    internal val transport: InAppTransport,
    internal val runMain: (Runnable) -> Unit,
    internal var now: () -> Long = { System.currentTimeMillis() },
    store: KeyValueStore = MemoryStore(),
) {
    companion object {
        private val mainLooperHandler by lazy { Handler(Looper.getMainLooper()) }
        @JvmStatic val shared: OryspathInApp by lazy { OryspathInApp(HttpTransport(), { r -> if (Looper.myLooper() == Looper.getMainLooper()) r.run() else mainLooperHandler.post(r) }) }
    }

    /** Runs on each button. Return true when the app handled it (for example opened a screen itself). */
    var onAction: ((InAppAction, InAppMessage) -> Boolean)? = null
    /** Draws messages; null turns drawing off. */
    var presenter: InAppPresenter? = ViewInAppPresenter()
    var debug = false

    internal var key = ""
        private set
    internal var host = "https://app.oryspath.com"
        private set
    private var scheme: String? = null
    internal var uid: String? = null
        private set
    internal var hash: String? = null
        private set
    var messages: List<InAppMessage> = emptyList()
        private set
    private var perSession = 1
    internal var session = SessionState()
        private set
    private var showing: InAppMessage? = null
    private var loading = false
    private var lastLoad = 0L
    private var timers = ArrayList<Runnable>()
    private var activity: WeakReference<Activity>? = null
    internal var appContext: android.content.Context? = null
        private set

    // ORY-157: events and push token.
    internal var store: KeyValueStore = store
        private set
    internal var queue = EventQueue(store)
        private set
    internal var tracking = store.get("tracking") != "off"
    internal var paused = false
    internal var retryAt = 0L
    internal var backoff = 5_000L
    private var sending = false
    private var flushTimer: Runnable? = null
    private var pushToken: String? = store.get("push.token")
    private var pushProvider = store.get("push.provider") ?: "fcm"

    /** Call once in Application.onCreate with the workspace's browser key (ory_pk_...). */
    @JvmOverloads
    fun configure(application: Application?, browserKey: String, host: String? = null, deepLinkScheme: String? = null) {
        if (!browserKey.startsWith("ory_pk_")) { log("configure needs a browser key that starts with ory_pk_. Never put a server key (ory_sk_) or the in-app key (ory_ih_) in an app."); return }
        key = browserKey
        if (host != null && host.startsWith("https://")) this.host = host.trimEnd('/')
        scheme = deepLinkScheme
        if (application != null && appContext == null) {
            appContext = application.applicationContext
            // Events kept on the phone survive a restart.
            val prefs = PrefsStore(application.applicationContext)
            store = prefs; queue = EventQueue(prefs)
            tracking = prefs.get("tracking") != "off"; pushToken = prefs.get("push.token"); pushProvider = prefs.get("push.provider") ?: "fcm"
            application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                var started = 0
                override fun onActivityStarted(a: Activity) { if (started++ == 0) { newSession(); flush() } }
                override fun onActivityStopped(a: Activity) { started = maxOf(0, started - 1); if (started == 0) flush() }
                override fun onActivityResumed(a: Activity) { activity = WeakReference(a); arm() }
                override fun onActivityPaused(a: Activity) { if (activity?.get() === a) activity = null }
                override fun onActivityCreated(a: Activity, b: Bundle?) {}
                override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
                override fun onActivityDestroyed(a: Activity) {}
            })
        }
    }

    /** After sign-in. The hash comes from your server. `traits` are profile attributes (never contact details:
     * email, phone and push tokens only come from your server or `setPushToken`). */
    @JvmOverloads
    fun identify(userId: String, userHash: String, traits: Map<String, Any?> = emptyMap()) {
        val h = userHash.lowercase()
        if (userId.isEmpty() || userId.length > 128 || !Regex("^[0-9a-f]{64}$").matches(h)) { log("identify needs the user ID and its 64-character user hash from your server"); return }
        runMain(Runnable {
            if (uid != userId) { if (uid != null) signingOut(); clear() }
            uid = userId; hash = h
            signedIn(traits)
            refresh(true)
        })
    }

    /** On sign-out: removes this phone's push token from the user, sends what is waiting, then forgets the user. */
    fun reset() = runMain(Runnable { signingOut(); uid = null; hash = null; clear() })

    /** Sends the event to Oryspath (it can start a journey) and shows a waiting "after this event" message. */
    @JvmOverloads
    fun track(event: String, properties: Map<String, Any?> = emptyMap()) = runMain(Runnable {
        enqueue("track", JSONObject().put("event", event).put("properties", Message.clean(properties)))
        if (showing != null) return@Runnable
        Rules.onEvent(event, messages, session, perSession, now())?.let { show(it) }
    })

    /** A screen the user opened (stored as the event "screen_viewed" with its name). */
    @JvmOverloads
    fun screen(name: String, properties: Map<String, Any?> = emptyMap()) = runMain(Runnable {
        enqueue("screen", JSONObject().put("name", name).put("properties", Message.clean(properties)))
    })

    /** Sends what is waiting now (it also goes on its own: 20 events, 30 seconds, or the app going to the background). */
    fun flush() = runMain(Runnable { send() })

    /** Off: nothing is sent and what is waiting is deleted (for your privacy screen). On again by default. */
    fun setTracking(enabled: Boolean) = runMain(Runnable {
        tracking = enabled
        store.put("tracking", if (enabled) null else "off")
        if (!enabled) { queue.removeIf { true }; flushTimer?.let { unschedule(it) }; flushTimer = null }
    })

    /** The FCM registration token (`FirebaseMessaging.getInstance().token`, and again in `onNewToken`). */
    fun setPushToken(token: String) = runMain(Runnable {
        pushToken = token; pushProvider = "fcm"
        store.put("push.token", token); store.put("push.provider", "fcm")
        registerPush()
    })

    /** Call when the user opens a notification, with the intent extras or the RemoteMessage data. Oryspath counts the
     * open on the message that sent it. */
    fun pushOpened(data: Map<String, String?>) {
        val id = data["message_id"] ?: return
        if (id.startsWith("msg_")) track("push_opened", mapOf("message_id" to id))
    }

    /** Same as `pushOpened(Map)`, from the launch intent's extras. */
    fun pushOpened(extras: Bundle?) {
        val id = extras?.getString("message_id") ?: return
        pushOpened(mapOf("message_id" to id))
    }

    /** Fetches the user's messages (at most once a minute unless forced). */
    @JvmOverloads
    fun refresh(force: Boolean = false) = runMain(Runnable {
        val u = uid ?: return@Runnable
        val h = hash ?: return@Runnable
        if (key.isEmpty() || loading) return@Runnable
        if (!force && now() - lastLoad < 60_000) { arm(); return@Runnable }
        loading = true; lastLoad = now()
        val body = JSONObject().put("k", key).put("uid", u).put("h", h).put("platform", "android").toString()
        transport.post("$host/api/v1/inapp/messages", body) { status, text ->
            runMain(Runnable {
                loading = false
                val r = if (status == 200 && text != null) Decode.response(text) else null
                if (r == null) { log("fetch failed ($status)"); return@Runnable }
                if (uid != u) return@Runnable // the user changed while loading
                messages = r.messages; perSession = r.perSession
                arm()
            })
        }
    })

    // ---------- inside ----------

    internal fun newSession() = runMain(Runnable { session = SessionState(); refresh(true) })

    private fun clear() { cancelTimers(); messages = emptyList(); session = SessionState(); lastLoad = 0 }

    private var mainHandler: Handler? = null
    private fun main(): Handler = mainHandler ?: Handler(Looper.getMainLooper()).also { mainHandler = it }
    /** Timers; tests replace both so no Android Looper is needed. */
    internal var schedule: (Runnable, Long) -> Unit = { r, ms -> main().postDelayed(r, ms) }
    internal var unschedule: (Runnable) -> Unit = { r -> main().removeCallbacks(r) }
    private fun cancelTimers() { for (t in timers) unschedule(t); timers.clear() }

    internal fun arm() {
        cancelTimers()
        if (showing != null) return
        Rules.onOpen(messages, session, perSession, now())?.let { show(it); return }
        for ((m, ms) in Rules.delayed(messages, session, perSession, now())) {
            val r = Runnable { if (showing == null && Rules.allowed(m, session, perSession, now())) show(m) }
            timers.add(r)
            schedule(r, ms)
        }
    }

    internal fun show(m: InAppMessage) {
        val p = presenter ?: return
        if (showing != null) return
        val a = activity?.get()
        if (a == null && p.needsActivity) return // no screen yet: arm() runs again when an activity resumes
        cancelTimers()
        showing = m
        session.record(m.id)
        report(m, InAppEvent.SHOWN)
        p.present(a, m) { ev, action ->
            runMain(Runnable {
                showing = null
                messages = messages.filter { it.id != m.id }
                report(m, ev)
                if (action != null) perform(action, m)
                arm()
            })
        }
    }

    private fun perform(a: InAppAction, m: InAppMessage) {
        if (onAction?.invoke(a, m) == true) return
        val ctx = activity?.get() ?: appContext ?: return
        val url = when (a) {
            is InAppAction.Url -> a.url
            is InAppAction.DeepLink -> Rules.deepLink(scheme, a.screen, a.params, a.fallback)
            is InAppAction.Call -> "tel:${a.number}"
            is InAppAction.Copy -> {
                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText(a.label, a.value)); null
            }
            is InAppAction.Dismiss -> null
        } ?: return
        try {
            val i = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
            if (ctx !is Activity) i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        } catch (e: Exception) { log("nothing can open $url") }
    }

    private fun report(m: InAppMessage, ev: InAppEvent) {
        val u = uid ?: return
        val h = hash ?: return
        val body = JSONObject().put("k", key).put("uid", u).put("h", h).put("id", m.id).put("ev", ev.wire).toString()
        transport.post("$host/api/v1/inapp/events", body) { status, _ -> if (status != 200) log("report ${ev.wire} failed ($status)") }
    }

    // ---------- events and push (ORY-157) ----------

    private fun enqueue(type: String, fields: JSONObject) {
        if (!tracking) return
        val e = Message.make(type, fields, now()) ?: run { log("$type is too large; not sent"); return }
        e.uid = uid
        queue.add(e, now())
        val u = uid
        if (u != null && queue.count(u) >= SEND_AT) send() else scheduleFlush(SEND_AFTER)
    }

    private fun signedIn(traits: Map<String, Any?>) {
        val u = uid ?: return
        paused = false; backoff = 5_000L; retryAt = 0L
        queue.claim(u)
        if (traits.isNotEmpty()) enqueue("identify", JSONObject().put("traits", Message.clean(traits)))
        registerPush()
        send()
    }

    private fun signingOut() {
        val u = uid ?: return
        val h = hash ?: return
        // The rest of this user's events go now; whatever cannot be sent is not kept for the next user.
        val left = queue.next(u)
        if (tracking && left.isNotEmpty() && !paused) post(left, u, h)
        queue.removeIf { it.uid == u }
        val t = pushToken
        if (t != null && store.get("push.sent") == "$u|$t") { postPush(false, t, u, h, null); store.put("push.sent", null) }
        flushTimer?.let { unschedule(it) }; flushTimer = null
    }

    /** Sends the token once per user and token (the server keeps one token per user: the phone used last). */
    private fun registerPush() {
        val u = uid ?: return
        val h = hash ?: return
        val t = pushToken ?: return
        if (key.isEmpty()) return
        val mark = "$u|$t"
        if (store.get("push.sent") == mark) return
        postPush(true, t, u, h) { ok -> if (ok) store.put("push.sent", mark) }
    }

    private fun postPush(on: Boolean, token: String, u: String, h: String, done: ((Boolean) -> Unit)?) {
        val body = JSONObject().put("k", key).put("uid", u).put("h", h).put("token", token).put("provider", pushProvider).put("on", on).toString()
        transport.post("$host/api/v1/app/push", body) { status, _ ->
            runMain(Runnable {
                if (status != 200) log("push token ${if (on) "save" else "remove"} failed ($status)")
                done?.invoke(status == 200)
            })
        }
    }

    private fun scheduleFlush(ms: Long) {
        if (flushTimer != null) return
        val r = Runnable { flushTimer = null; send() }
        flushTimer = r
        schedule(r, ms)
    }

    private fun send() {
        flushTimer?.let { unschedule(it) }; flushTimer = null
        if (!tracking || paused || sending || key.isEmpty()) return
        val u = uid ?: return
        val h = hash ?: return
        if (now() < retryAt) { scheduleFlush(retryAt - now()); return }
        queue.prune(now())
        val batch = queue.next(u)
        if (batch.isEmpty()) return
        post(batch, u, h)
    }

    private fun post(batch: List<QueuedEvent>, u: String, h: String) {
        val arr = org.json.JSONArray()
        for (e in batch) try { arr.put(JSONObject(e.json)) } catch (x: Exception) { /* dropped below */ }
        val body = JSONObject().put("k", key).put("uid", u).put("h", h).put("batch", arr).toString()
        sending = true
        transport.post("$host/api/v1/app/events", body) { status, _ ->
            runMain(Runnable {
                sending = false
                when (status) {
                    200 -> {
                        // Accepted, stored before (duplicate) or refused one by one: none come back.
                        queue.remove(batch.map { it.id }.toSet())
                        backoff = 5_000L; retryAt = 0L
                        if (uid == u && queue.count(u) > 0) send()
                    }
                    0, 408, 425, 429, in 500..599 -> {
                        retryAt = now() + backoff
                        scheduleFlush(backoff)
                        backoff = minOf(backoff * 2, MAX_BACKOFF)
                    }
                    else -> {
                        // Wrong key, wrong hash, in-app off: keep the events and wait for the next identify.
                        paused = true
                        log("events refused ($status); check the browser key and the user hash. Waiting for the next identify.")
                    }
                }
            })
        }
    }

    internal fun log(s: String) { if (debug) Log.d("Oryspath", s) }
}

private const val SEND_AT = 20
private const val SEND_AFTER = 30_000L
private const val MAX_BACKOFF = 600_000L
