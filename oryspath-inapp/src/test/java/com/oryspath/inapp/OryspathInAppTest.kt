package com.oryspath.inapp

import android.app.Activity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val SAMPLE = """
{"messages":[
 {"v":1,"id":"msg_1","layout":"modal","title":"Hi Kim","body":"b","accent":"#ff5500","font":"rounded","frequency":"session","shows":0,"lastShownAt":null,
  "trigger":{"on":"open"},
  "blocks":[{"type":"image","src":"http://insecure.example/a.png"},{"type":"heading","text":"Hi Kim","align":"center"},{"type":"html","html":"<script>"},{"type":"text","text":"Line"},{"type":"offer","text":"10% off","terms":"Ends Sunday"}],
  "buttons":[{"id":"a1","type":"url","label":"Shop","url":"javascript:alert(1)"},{"id":"a2","type":"deeplink","label":"Open","screen":"wallet/topup","params":"src=push"},{"id":"a3","type":"dismiss","label":"Later"}]},
 {"v":1,"id":"msg_2","layout":"banner","title":"Cart","body":"","accent":"bad","frequency":"once","shows":0,"lastShownAt":null,"trigger":{"on":"event","event":"cart_viewed"},"blocks":[],"buttons":[]},
 {"v":2,"id":"msg_3","layout":"modal","trigger":{"on":"open"}},
 {"v":1,"id":"msg_4","layout":"sideways","title":"Day","frequency":"day","shows":1,"lastShownAt":"2026-12-08T00:00:00.000Z","trigger":{"on":"delay","seconds":9999},"blocks":[],"buttons":[]}
],"perSession":2}
"""
private val NOW = Decode.date("2026-12-08T10:00:00Z")!!

class FakeTransport : InAppTransport {
    val sent = ArrayList<Pair<String, JSONObject>>()
    var status = 200
    override fun post(url: String, body: String, done: (Int, String?) -> Unit) {
        sent.add(url to JSONObject(body))
        done(status, if (url.endsWith("/messages")) SAMPLE else "{\"ok\":true}")
    }
}

class FakePresenter : InAppPresenter {
    override val needsActivity = false
    val shown = ArrayList<InAppMessage>()
    var done: ((InAppEvent, InAppAction?) -> Unit)? = null
    override fun present(activity: Activity?, message: InAppMessage, done: (InAppEvent, InAppAction?) -> Unit) { shown.add(message); this.done = done }
}

class OryspathInAppTest {
    @Test fun decodeChecksEveryAddress() {
        val r = Decode.response(SAMPLE)!!
        assertEquals(2, r.perSession)
        assertEquals(listOf("msg_1", "msg_2", "msg_4"), r.messages.map { it.id })
        val m = r.messages[0]
        assertEquals(listOf(InAppBlock.Heading("Hi Kim", true), InAppBlock.Text("Line", false), InAppBlock.Offer("10% off", "Ends Sunday")), m.blocks)
        assertEquals(listOf(InAppAction.DeepLink("a2", "Open", "wallet/topup", "src=push", null)), m.buttons)
        assertEquals("#ff5500", m.accent)
        assertEquals("rounded", m.font)
        assertEquals("#13294b", r.messages[1].accent)
        assertEquals(InAppLayout.MODAL, r.messages[2].layout)
        assertNull(Decode.response("not json"))
    }

    @Test fun rules() {
        val r = Decode.response(SAMPLE)!!
        val s = SessionState()
        assertEquals("msg_1", Rules.onOpen(r.messages, s, 2, NOW)?.id)
        s.record("msg_1")
        assertNull(Rules.onOpen(r.messages, s, 2, NOW))
        assertEquals("msg_2", Rules.onEvent("cart_viewed", r.messages, s, 2, NOW)?.id)
        assertNull(Rules.onEvent("other", r.messages, s, 2, NOW))
        assertTrue("a day message shown 10 hours ago waits", Rules.delayed(r.messages, SessionState(), 2, NOW).isEmpty())
        assertEquals(600_000L, Rules.delayed(r.messages, SessionState(), 2, NOW + 20 * 3600_000L).first().second)
        val full = SessionState().apply { record("x"); record("y") }
        assertNull(Rules.onOpen(r.messages, full, 2, NOW))
        assertEquals("myapp://wallet/topup?src=push", Rules.deepLink("myapp", "wallet/topup", "src=push", null))
        assertEquals("https://x.example/home", Rules.deepLink(null, "home", null, "https://x.example/home"))
        assertNull(Rules.deepLink("bad scheme", "home", null, null))
    }

    @Test fun flowShowsReportsAndNeedsTheHash() {
        val t = FakeTransport()
        val p = FakePresenter()
        val sdk = OryspathInApp(t, { it.run() }, { NOW })
        sdk.schedule = { _, _ -> }
        sdk.unschedule = { }
        sdk.presenter = p
        sdk.configure(null, "ory_sk_wrong")
        assertEquals("", sdk.key)
        sdk.configure(null, "ory_pk_test", "https://api.example")
        sdk.identify("u1", "short")
        assertTrue(t.sent.isEmpty())
        sdk.identify("u1", "A".repeat(64))
        assertEquals("https://api.example/api/v1/inapp/messages", t.sent.first().first)
        assertEquals("a".repeat(64), t.sent.first().second.getString("h"))
        assertEquals("android", t.sent.first().second.getString("platform"))
        assertEquals(listOf("msg_1"), p.shown.map { it.id })
        assertEquals("shown", t.sent.last().second.getString("ev"))
        var handled: InAppAction? = null
        sdk.onAction = { a, _ -> handled = a; true }
        p.done!!(InAppEvent.CLICKED, p.shown[0].buttons[0])
        assertEquals("clicked", t.sent.last().second.getString("ev"))
        assertEquals("a2", handled?.id)
        sdk.track("cart_viewed")
        assertEquals(listOf("msg_1", "msg_2"), p.shown.map { it.id })
        p.done!!(InAppEvent.CLOSED, null)
        sdk.track("cart_viewed")
        assertEquals(2, p.shown.size)
        sdk.reset()
        assertTrue(sdk.messages.isEmpty())
    }
}
