package com.khadija.app.safety

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Same cases as evals/test_evals.py RulesParity (app/src/test/resources/chat_rules_cases.json). */
class ChatRulesTest {
    private val cases = JSONObject(
        javaClass.classLoader!!.getResourceAsStream("chat_rules_cases.json")!!.bufferedReader(Charsets.UTF_8).use { it.readText() })

    @Test
    fun conversations() {
        val list = cases.getJSONArray("conversations")
        for (i in 0 until list.length()) {
            val c = list.getJSONObject(i)
            val r = ChatRules()
            val steps = c.getJSONArray("steps")
            for (j in 0 until steps.length()) {
                val step = steps.getJSONObject(j)
                val e = step.getJSONObject("expect")
                val d = r.onUserMessage(step.getString("user"), c.getString("gender"), c.optBoolean("mode", false))
                val where = c.getString("name") + " step " + j + ": " + step.getString("user")
                assertEquals(where, if (e.isNull("fixed")) null else e.getString("fixed"), if (d.fixed) d.name else null)
                assertEquals(where, e.getBoolean("note"), d.note.isNotEmpty())
                assertEquals(where, e.getBoolean("after"), d.after != null)
                assertEquals(where, if (e.isNull("exercise")) null else e.getString("exercise"), d.exerciseId)
            }
        }
    }

    @Test
    fun trim() {
        val list = cases.getJSONArray("trim")
        val r = ChatRules()
        for (i in 0 until list.length()) {
            val c = list.getJSONObject(i)
            assertEquals(c.getString("text"), r.trimQuestions(c.getString("reply")))
        }
    }

    @Test
    fun polish() {
        val list = cases.getJSONArray("polish")
        val r = ChatRules()
        for (i in 0 until list.length()) {
            val c = list.getJSONObject(i)
            assertEquals(c.getString("text"), r.polish(c.getString("reply"), c.getString("gender")))
        }
    }

    @Test
    fun stateSurvivesSaveAndRestore() {
        val a = ChatRules()
        a.onUserMessage("ماما ماتت امبارح", "f")
        val b = ChatRules()
        b.restore(a.save())
        assertTrue(b.onUserMessage("قلقانة", "f").note.isNotEmpty())
    }
}
