package com.khadija.app.safety

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgePolicyTest {
    private val day = AgePolicy.DELAY_MS

    @Test fun firstAnswerAppliesAtOnce() {
        assertNull(AgePolicy().effective(0))
        assertEquals("teen", AgePolicy().change("teen", 0).effective(0))
        assertEquals("adult", AgePolicy().change("adult", 0).effective(0))
    }

    @Test fun youngerAppliesAtOnce() {
        val p = AgePolicy("adult").change("teen", 5)
        assertEquals("teen", p.effective(5))
        assertEquals("u13", p.change("u13", 6).effective(6))
    }

    @Test fun olderWaitsADay() {
        val p = AgePolicy("teen").change("adult", 1000)
        assertEquals("teen", p.effective(1000 + day - 1))
        assertEquals("adult", p.effective(1000 + day))
        assertEquals(AgePolicy("adult"), p.settle(1000 + day))
    }

    @Test fun goingBackDownCancelsAPendingChange() {
        val p = AgePolicy("teen").change("adult", 0).change("teen", 10)
        assertEquals(AgePolicy("teen"), p)
        assertEquals("teen", p.effective(10 + day))
    }

    @Test fun survivesSaving() {
        val p = AgePolicy("teen").change("adult", 77)
        assertEquals(p, AgePolicy.fromJson(p.toJson()))
        assertEquals(AgePolicy(), AgePolicy.fromJson("garbage"))
    }
}
