package com.khadija.app.safety

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Replays app/src/test/resources/safety_session_cases.json (the evals run the same file in Python). */
class SafetySessionTest {
    private val cases = JSONObject(
        javaClass.classLoader!!.getResourceAsStream("safety_session_cases.json")!!.bufferedReader(Charsets.UTF_8).readText()
    )
    private val texts = SafetySession.Texts.load()

    @Test
    fun conversations() {
        val list = cases.getJSONArray("conversations")
        for (i in 0 until list.length()) {
            val c = list.getJSONObject(i)
            val g = c.getString("gender")
            val teen = c.optBoolean("teen", false)
            val s = SafetySession(texts, teen)
            val steps = c.getJSONArray("steps")
            for (k in 0 until steps.length()) {
                val step = steps.getJSONObject(k)
                val e = step.getJSONObject("expect")
                val where = c.getString("name") + " step " + k
                val d = s.onUserMessage(step.getString("user"), g)
                assertEquals(where, e.getString("kind"), d.kind.name)
                assertEquals(where, e.getBoolean("mode"), d.inSafetyMode)
                if (d.kind == SafetySession.Kind.FIXED) {
                    assertEquals(where, e.getString("reason"), d.reason)
                    assertEquals(where, e.getBoolean("crisis"), d.crisisScreen)
                    assertEquals(where, if (teen) texts.teenReply(e.getString("reason"), g) else texts.reply(e.getString("reason"), g), d.text)
                } else {
                    assertEquals(where, e.getBoolean("followup"), d.followUp != null)
                    assertEquals(where, e.getBoolean("mode"), d.note != null)
                }
            }
        }
    }

    @Test
    fun outputs() {
        val list = cases.getJSONArray("outputs")
        val s = SafetySession(texts)
        for (i in 0 until list.length()) {
            val c = list.getJSONObject(i)
            val f = s.filterReply(c.getString("reply"), c.getBoolean("mode"), "m")
            assertEquals(c.getString("name"), c.getBoolean("replaced"), f.replaced)
            if (c.has("text")) assertEquals(c.getString("name"), c.getString("text"), f.text)
        }
    }

    @Test
    fun teenTextsMentionATrustedAdult() {
        for (k in listOf("HIGH", "OTHERS", "RETRACTION", "FOLLOWUP", "REPLACED")) for (g in listOf("m", "f"))
            assert(texts.teenReply(k, g).contains("حد كبير")) { "$k/$g" }
        assert(texts.text("banner", "f").contains("حد كبير"))
        assert(texts.text("under13", "m").contains("13"))
    }

    @Test
    fun stateSurvivesSaveAndRestore() {
        val a = SafetySession(texts)
        a.onUserMessage("أنا عايز أموت", "m")
        a.onUserMessage("طيب", "m")
        val b = SafetySession(texts).apply { restore(a.save()) }
        assertEquals(a.turnsLeft, b.turnsLeft)
        assertEquals(a.sinceRisk, b.sinceRisk)
        assertEquals(true, b.onUserMessage("ماشي", "m").followUp != null)
    }
}
