package com.oryspath.inapp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val CAMPAIGNS = """
{"campaigns":[
 {"id":"CMP-1001","type":"game","test":true,"headline":"Spin and win","subline":"Once a day","cta":"Join","points":["Spin once a day",""],
  "rulesUrl":"javascript:alert(1)","rulesText":"Rules here","startAt":"2026-12-01T00:00:00.000Z","endAt":"2026-12-31T00:00:00.000Z","join":"manual",
  "me":{"status":"joined","progress":2,"target":5,"blocked":"waiting"},
  "game":{"kind":"quiz","playsLeft":1,"playsLeftTotal":3,"prizes":[{"id":"p1","label":"$5 voucher","money":true,"chancePct":12.5}],
          "quiz":[{"q":"2+2?","options":["3","4"]},{"q":"bad","options":["only one"]}]}},
 {"id":"CMP 1002","type":"mission","me":{"status":"invited"}},
 {"id":"CMP-1003","type":"leaderboard","me":{"status":"joined","score":40,"rank":2},
  "board":{"final":false,"minScore":10,"top":[{"rank":1,"name":"Player 4821"},{"rank":2,"name":"Kim","you":true,"score":40}],"prizes":[{"from":1,"to":3},{"from":5,"to":2}]}},
 {"id":"CMP-1004","type":"referral","me":{"status":"joined"},"referral":{"code":"ABC123","days":14,"cap":5,"friends":{"pending":1,"qualified":2,"rewarded":2}}},
 {"id":"CMP-1005","type":"collect","me":{"status":"done"},"collect":{"cards":[{"id":"a","label":"Gold","count":1,"chancePct":10}],"have":1,"of":1,"cardsLeft":0,"complete":true}}
]}
"""

class CampaignTransport : InAppTransport {
    val sent = ArrayList<Pair<String, JSONObject>>()
    val replies = HashMap<String, Pair<Int, String>>()
    override fun post(url: String, body: String, done: (Int, String?) -> Unit) {
        sent.add(url to JSONObject(body))
        val path = url.substringAfter("https://app.oryspath.com")
        val r = replies[path] ?: (404 to "{\"error\":\"not_found\"}")
        done(r.first, r.second)
    }
}

class CampaignTest {
    @Test fun decode() {
        val list = CampaignDecode.campaigns(CAMPAIGNS)!!
        assertEquals(listOf("CMP-1001", "CMP-1003", "CMP-1004", "CMP-1005"), list.map { it.id })
        val g = list[0]
        assertTrue(g.test)
        assertNull("only https rules links", g.rulesUrl)
        assertEquals("Rules here", g.rulesText)
        assertEquals(listOf("Spin once a day"), g.points)
        assertEquals("waiting", g.me.blocked)
        assertEquals(1, g.game!!.quiz.size)
        assertEquals(12.5, g.game!!.prizes[0].chancePct!!, 0.001)
        assertEquals(true, list[1].board!!.top.last().you)
        assertEquals(listOf(1..3), list[1].board!!.prizes)
        assertNull(list[1].board!!.top.first().score)
        assertEquals("ABC123", list[2].referral!!.code)
        assertTrue(list[3].collect!!.complete)
    }

    @Test fun playKeyIsNewEachTime() {
        val a = CampaignDecode.playKey(); val b = CampaignDecode.playKey()
        assertEquals(32, a.length)
        assertNotEquals(a, b)
        assertTrue(a.all { it.isLetterOrDigit() })
    }

    @Test fun errorsAreWords() {
        assertEquals("No plays left today. Come back tomorrow.", CampaignDecode.error(409, "{\"error\":\"come_back_tomorrow\"}").message)
        assertEquals("Too many tries. Wait a minute and try again.", CampaignDecode.error(429, null).message)
        assertEquals("Something went wrong. Please try again.", CampaignDecode.error(500, "x").message)
    }

    @Test fun callsCarryTheUserHashAndANewKey() {
        val t = CampaignTransport()
        t.replies["/api/v1/inapp/campaigns"] = 200 to CAMPAIGNS
        t.replies["/api/v1/inapp/campaigns/play"] = 200 to "{\"result\":{\"status\":\"won\",\"prize\":{\"id\":\"p1\",\"label\":\"\$5 voucher\"}},\"campaign\":{\"id\":\"CMP-1001\",\"me\":{\"status\":\"joined\"}}}"
        val sdk = OryspathInApp(t, { it.run() })
        sdk.presenter = null
        var got: List<Campaign>? = null
        sdk.campaigns { got = it }
        assertEquals("nothing before identify", emptyList<Campaign>(), got)
        assertTrue(t.sent.isEmpty())

        sdk.configure(null, "ory_pk_test")
        sdk.schedule = { _, _ -> }
        sdk.identify("u1", "a".repeat(64))
        sdk.campaigns { got = it }
        assertEquals(4, got!!.size)
        var outcome: CampaignPlayResult? = null
        sdk.playCampaign("CMP-1001", listOf(1)) { r -> if (r is CampaignResult.Ok) outcome = r.value.first }
        assertEquals("You won: \$5 voucher", outcome!!.message)
        val play = t.sent.last { it.first.endsWith("/campaigns/play") }.second
        assertEquals("u1", play.getString("uid"))
        assertEquals(64, play.getString("h").length)
        assertEquals(32, play.getString("key").length)
        assertEquals(1, play.getJSONArray("answers").getInt(0))

        var err: CampaignError? = null
        sdk.joinCampaign("CMP-9") { r -> if (r is CampaignResult.Failed) err = r.error }
        assertEquals("This campaign is not available.", err!!.message)
    }
}
