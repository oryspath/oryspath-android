package com.oryspath.inapp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class TrackingTest {
    private val hash = "b".repeat(64)
    private var clock = 1_796_900_000_000L

    private fun make(t: FakeTransport, store: KeyValueStore = MemoryStore()): OryspathInApp {
        val sdk = OryspathInApp(t, { it.run() }, { clock }, store)
        sdk.presenter = null
        sdk.schedule = { _, _ -> }
        sdk.unschedule = { }
        sdk.configure(null, "ory_pk_test", "https://api.example")
        return sdk
    }
    private fun events(t: FakeTransport) = t.sent.filter { it.first.endsWith("/api/v1/app/events") }.map { it.second }
    private fun pushes(t: FakeTransport) = t.sent.filter { it.first.endsWith("/api/v1/app/push") }.map { it.second }

    @Test fun eventsBeforeSignInGoWithTheUserWhoSignsIn() {
        val t = FakeTransport()
        val sdk = make(t)
        sdk.track("app_opened", mapOf("build" to 7, "when" to Date(0), "bad" to Any(), "nested" to mapOf("a" to listOf(1, 2))))
        sdk.screen("Welcome")
        assertTrue("no user hash yet: nothing leaves the phone", events(t).isEmpty())
        assertEquals(2, sdk.queue.events.size)
        sdk.identify("u1", hash, mapOf("plan" to "pro"))
        val sent = events(t).first()
        assertEquals("u1", sent.getString("uid"))
        assertEquals(hash, sent.getString("h"))
        assertEquals("ory_pk_test", sent.getString("k"))
        val batch = sent.getJSONArray("batch")
        assertEquals(listOf("track", "screen", "identify"), (0 until batch.length()).map { batch.getJSONObject(it).getString("type") })
        val props = batch.getJSONObject(0).getJSONObject("properties")
        assertEquals(7, props.getInt("build"))
        assertEquals("1970-01-01T00:00:00.000Z", props.getString("when"))
        assertFalse("values JSON cannot carry are dropped", props.has("bad"))
        assertEquals(2, props.getJSONObject("nested").getJSONArray("a").length())
        assertEquals(36, batch.getJSONObject(0).getString("messageId").length)
        assertTrue("sent and removed", sdk.queue.events.isEmpty())
    }

    @Test fun queueSurvivesARestartAndRetriesWithoutDuplicates() {
        val store = MemoryStore()
        val t = FakeTransport(); t.status = 0
        val sdk = make(t, store)
        sdk.identify("u1", hash)
        sdk.track("a"); sdk.flush()
        val first = events(t).last().getJSONArray("batch").getJSONObject(0).getString("messageId")
        assertEquals("no network: kept", 1, sdk.queue.events.size)
        assertEquals("the wait doubles", 10_000L, sdk.backoff)
        val t2 = FakeTransport()
        val again = make(t2, store)
        assertEquals(1, again.queue.events.size)
        again.identify("u1", hash)
        assertEquals("the same messageId, stored once by the server", first, events(t2).first().getJSONArray("batch").getJSONObject(0).getString("messageId"))
        assertTrue(again.queue.events.isEmpty())
    }

    @Test fun refusedEventsWaitForTheNextIdentify() {
        val t = FakeTransport(); t.status = 401
        val sdk = make(t)
        sdk.identify("u1", hash)
        sdk.track("a"); sdk.flush()
        assertTrue(sdk.paused)
        val n = events(t).size
        sdk.track("b"); sdk.flush()
        assertEquals("paused until identify", n, events(t).size)
        t.status = 200
        sdk.identify("u1", hash)
        assertTrue(sdk.queue.events.isEmpty())
    }

    @Test fun eventsGoInGroupsAfter30SecondsOr20Events() {
        val t = FakeTransport()
        val sdk = make(t)
        val waits = mutableListOf<Pair<Runnable, Long>>()
        sdk.schedule = { r, ms -> waits.add(r to ms) }
        sdk.identify("u1", hash)
        val n = events(t).size
        repeat(3) { sdk.track("tap") }
        assertEquals("nothing leaves yet", n, events(t).size)
        assertEquals("one timer for the whole group", listOf(30_000L), waits.map { it.second })
        waits[0].first.run()
        assertEquals(3, events(t).last().getJSONArray("batch").length())
        repeat(20) { sdk.track("tap") }
        assertEquals("20 waiting go at once", 20, events(t).last().getJSONArray("batch").length())
        sdk.track("checkout_completed"); sdk.flush()
        assertEquals("flush does not wait", 1, events(t).last().getJSONArray("batch").length())
    }

    @Test fun queueLimits() {
        val q = EventQueue(MemoryStore())
        for (i in 0 until EventQueue.MAX_EVENTS + 5) q.add(Message.make("track", JSONObject().put("event", "e$i"), clock)!!, clock)
        assertEquals("the oldest go first", EventQueue.MAX_EVENTS, q.events.size)
        val old = Message.make("track", JSONObject().put("event", "old"), clock - 8 * 86_400_000L)!!.also { it.uid = "u1" }
        q.add(old, clock)
        assertFalse("older than 7 days", q.events.any { it.id == old.id })
        val anon = Message.make("track", JSONObject().put("event", "anon"), clock - 25 * 3_600_000L)!!
        q.add(anon, clock)
        assertFalse("before sign-in, kept 24 hours", q.events.any { it.id == anon.id })
        assertNull("too large", Message.make("track", JSONObject().put("event", "big").put("properties", JSONObject().put("x", "x".repeat(20_000))), clock))
    }

    @Test fun pushTokenIsSavedOnceAndRemovedOnSignOut() {
        val t = FakeTransport()
        val sdk = make(t)
        sdk.setPushToken("fcm-" + "z".repeat(60))
        assertTrue("waits for the signed-in user", pushes(t).isEmpty())
        sdk.identify("u1", hash)
        assertEquals(1, pushes(t).size)
        assertEquals("fcm", pushes(t)[0].getString("provider"))
        assertTrue(pushes(t)[0].getBoolean("on"))
        sdk.identify("u1", hash)
        assertEquals("not sent again for the same user and token", 1, pushes(t).size)
        sdk.pushOpened(mapOf("message_id" to "msg_42"))
        sdk.pushOpened(mapOf("other" to "x"))
        sdk.reset()
        assertFalse(pushes(t).last().getBoolean("on"))
        val batch = events(t).last().getJSONArray("batch")
        assertEquals(1, batch.length())
        assertEquals("push_opened", batch.getJSONObject(0).getString("event"))
        assertEquals("msg_42", batch.getJSONObject(0).getJSONObject("properties").getString("message_id"))
        sdk.identify("u2", hash)
        assertEquals("the next user on this phone gets the token", "u2", pushes(t).last().getString("uid"))
    }

    @Test fun trackingOff() {
        val t = FakeTransport()
        val sdk = make(t)
        sdk.identify("u1", hash)
        sdk.setTracking(false)
        sdk.track("a"); sdk.flush()
        assertTrue(events(t).isEmpty())
        assertTrue(sdk.queue.events.isEmpty())
    }
}
