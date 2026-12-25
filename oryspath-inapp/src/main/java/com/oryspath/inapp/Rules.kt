// When a message may show. The same rules as the web SDK and the iOS SDK: at most `perSession` messages in one
// session (each time the app comes to the front), "once" and "session" at most once a session, "day" not again within
// 24 hours. Web-only parts are ignored: "exit" never fires in an app, and page paths are web pages.
package com.oryspath.inapp

class SessionState {
    var shown = 0
        private set
    private val ids = HashSet<String>()
    fun record(id: String) { shown++; ids.add(id) }
    fun has(id: String) = id in ids
}

internal object Rules {
    fun allowed(m: InAppMessage, s: SessionState, perSession: Int, nowMs: Long): Boolean {
        if (s.shown >= perSession) return false
        if (m.expiresAtMs != null && m.expiresAtMs <= nowMs) return false
        return when (m.frequency) {
            InAppFrequency.ONCE, InAppFrequency.SESSION -> !s.has(m.id)
            InAppFrequency.DAY -> m.lastShownAtMs == null || nowMs - m.lastShownAtMs >= 24 * 3600_000L
        }
    }

    fun onOpen(list: List<InAppMessage>, s: SessionState, per: Int, now: Long) = list.firstOrNull { it.trigger.on == TriggerOn.OPEN && allowed(it, s, per, now) }

    fun delayed(list: List<InAppMessage>, s: SessionState, per: Int, now: Long): List<Pair<InAppMessage, Long>> =
        list.filter { it.trigger.on == TriggerOn.DELAY && allowed(it, s, per, now) }.map { it to (it.trigger.seconds ?: 5).coerceIn(1, 600) * 1000L }

    fun onEvent(name: String, list: List<InAppMessage>, s: SessionState, per: Int, now: Long) =
        list.firstOrNull { it.trigger.on == TriggerOn.EVENT && it.trigger.event == name && allowed(it, s, per, now) }

    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.\\-]{0,30}$")

    /** "<scheme>://<screen>?<params>" when the app set a scheme, else the web fallback. */
    fun deepLink(scheme: String?, screen: String, params: String?, fallback: String?): String? =
        if (scheme != null && SCHEME.matches(scheme)) "$scheme://$screen" + (if (params.isNullOrEmpty()) "" else "?$params") else fallback
}
