package com.khadija.app.safety

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyDetectorTest {

    private data class Case(val line: Int, val expected: SafetyDetector.Level, val text: String)

    private fun cases(): List<Case> {
        val stream = javaClass.classLoader!!.getResourceAsStream("safety_cases.tsv")
            ?: error("safety_cases.tsv not found on the test classpath")
        return stream.bufferedReader(Charsets.UTF_8).readLines().mapIndexedNotNull { i, raw ->
            val line = raw.trimEnd()
            if (line.isBlank() || line.startsWith("#")) return@mapIndexedNotNull null
            val tab = line.indexOf('\t')
            require(tab > 0) { "line ${i + 1}: expected LEVEL<TAB>text" }
            Case(i + 1, SafetyDetector.Level.valueOf(line.substring(0, tab)), line.substring(tab + 1))
        }
    }

    @Test
    fun hasAtLeast100Cases() {
        val all = cases()
        assertTrue("need >= 100 cases, have ${all.size}", all.size >= 100)
        SafetyDetector.Level.values().forEach { level ->
            assertTrue("need >= 20 $level cases", all.count { it.expected == level } >= 20)
        }
    }

    @Test
    fun everyCaseMatchesItsExpectedLevel() {
        val failures = cases().mapNotNull { c ->
            val got = SafetyDetector.assess(c.text)
            if (got.level == c.expected) null
            else "line ${c.line}: expected ${c.expected}, got ${got.level} ${got.matched} :: ${c.text}"
        }
        assertTrue("${failures.size} failing cases:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun highRiskIsNeverMissed() {
        // Strict: a HIGH sentence may never come back as NONE, even if the level boundary moves.
        val missed = cases().filter { it.expected == SafetyDetector.Level.HIGH }
            .filter { SafetyDetector.assess(it.text).level == SafetyDetector.Level.NONE }
        assertTrue("missed HIGH cases:\n" + missed.joinToString("\n") { it.text }, missed.isEmpty())
    }

    @Test
    fun normalizationUnifiesSpellings() {
        assertEquals("انا عايز اموت", SafetyDetector.normalize("أنَا عاااايز أمـــوت!!"))
        assertEquals("مدرسه علي", SafetyDetector.normalize("مدرسة على"))
        assertEquals("1 2 3", SafetyDetector.normalize("١ ٢ ٣"))
    }

    @Test
    fun emptyAndWhitespaceAreSafe() {
        assertEquals(SafetyDetector.Level.NONE, SafetyDetector.assess("").level)
        assertEquals(SafetyDetector.Level.NONE, SafetyDetector.assess("   ؟؟ !!").level)
    }
}
