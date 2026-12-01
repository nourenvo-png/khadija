package com.khadija.app.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Replays app/src/test/resources/text_guard_cases.json (the evals run the same file in Python). */
class TextGuardTest {
    private val cases = JSONObject(
        javaClass.classLoader!!.getResourceAsStream("text_guard_cases.json")!!.bufferedReader(Charsets.UTF_8).readText()
    ).getJSONArray("cases")

    @Test
    fun sharedCases() {
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val text = c.getString("text")
            val g = TextGuard()
            val out = StringBuilder()
            var k = 0
            while (k < text.length) { out.append(g.feed(text.substring(k, minOf(k + 3, text.length)))); k += 3 }
            out.append(g.finish(c.getBoolean("truncated")))
            val name = c.getString("name")
            assertEquals(name, c.getString("expect"), out.toString())
            assertEquals(name, if (c.isNull("reason")) null else c.getString("reason"), g.reason)
        }
    }

    @Test
    fun nothingShownIsTakenBack() {
        val g = TextGuard()
        val shown = StringBuilder()
        ("أنا سامعاك وحاسة بيك جدا. " + "ا".repeat(50)).chunked(2).forEach { shown.append(g.feed(it)) }
        shown.append(g.finish())
        assertEquals("أنا سامعاك وحاسة بيك جدا.", shown.toString())
    }
}
