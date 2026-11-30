package com.khadija.app.safety

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The emergency numbers live in ONE file and every entry must stay marked for human verification. */
class EmergencyConfigTest {
    private val file = listOf("src/main/assets/emergency.json", "app/src/main/assets/emergency.json")
        .map(::File).first { it.exists() }
    private val text = file.readText(Charsets.UTF_8)

    @Test
    fun everyNumberIsMarkedForVerification() {
        val entries = Regex("\\{[^{}]*\"number\"[^{}]*\\}").findAll(text).map { it.value }.toList()
        assertTrue("no numbers found", entries.isNotEmpty())
        entries.forEach { assertTrue("missing TODO: VERIFY in $it", it.contains("TODO: VERIFY")) }
    }

    @Test
    fun numbersAreDigitsOrEmpty() {
        Regex("\"number\"\\s*:\\s*\"([^\"]*)\"").findAll(text).forEach {
            val n = it.groupValues[1]
            assertTrue("bad number '$n'", n.isEmpty() || n.matches(Regex("\\+?[0-9]{3,15}")))
        }
    }
}
