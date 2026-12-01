package com.khadija.app.privacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactorTest {
    private fun r(s: String, names: List<String> = emptyList()) = Redactor.redact(s, names)

    @Test fun phones() {
        assertEquals("كلمني على [رقم] بالليل", r("كلمني على 01012345678 بالليل"))
        assertEquals("رقمي [رقم]", r("رقمي +20 101 234 5678"))
        assertEquals("رقمي [رقم]", r("رقمي ٠١٠١٢٣٤٥٦٧٨"))
        assertEquals("أرضي [رقم]", r("أرضي 02-2345-6789"))
    }

    @Test fun idsEmailsLinksHandles() {
        assertEquals("الرقم القومي [رقم]", r("الرقم القومي 29801011234567"))
        assertEquals("ابعتلي على [إيميل]", r("ابعتلي على nour.ahmed@gmail.com"))
        assertEquals("شوف [لينك] ده", r("شوف https://example.com/x?y=1 ده"))
        assertEquals("تابعني [حساب]", r("تابعني @nour_99"))
    }

    @Test fun namesAndAddresses() {
        assertEquals("[اسم] زعلانة مني", r("سارة زعلانة مني", listOf("سارة")))
        assertEquals("أنا اسمي [اسم] وتعبان", r("أنا اسمي كريم وتعبان"))
        assertTrue(r("ساكن في شارع التحرير جنب الجامع").contains("[عنوان]"))
        assertFalse(r("ساكن في شارع التحرير جنب الجامع").contains("التحرير"))
    }

    @Test fun keepsOrdinaryText() {
        val s = "عندي امتحان الساعة 9 ومش نايم بقالي 3 أيام"
        assertEquals(s, r(s))
    }

    @Test fun nameMatchingIsWholeWord() {
        assertEquals("نورا صاحبتي", r("نورا صاحبتي", listOf("نور")))
    }
}
