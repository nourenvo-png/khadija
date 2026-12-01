package com.khadija.app.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MemoryTest {
    /** Reversible stand-in for the Android Keystore. */
    private val xor = object : Crypto {
        override fun encrypt(plain: ByteArray) = plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun decrypt(data: ByteArray) = encrypt(data)
    }

    @Test fun parsesOnlyBulletedNotes() {
        val text = """
            تمام، دي الملاحظات:
            - بيشتغل في كول سنتر بالليل
            • تمرين التنفّس ساعده
            1) خايف من مديره
            - مفيش
            - x
        """.trimIndent()
        assertEquals(listOf("بيشتغل في كول سنتر بالليل", "تمرين التنفّس ساعده", "خايف من مديره"), MemoryCodec.parseSummary(text))
    }

    @Test fun mergeKeepsNewestFirstWithoutDuplicates() {
        val merged = MemoryCodec.merge(listOf("أ قديم", "تمرين التنفّس ساعده"), listOf("ب جديد", "تمرين التنفّس ساعده."))
        assertEquals(listOf("ب جديد", "تمرين التنفّس ساعده.", "أ قديم"), merged)
        assertEquals(MemoryCodec.MAX_ITEMS, MemoryCodec.merge((1..20).map { "قديم $it" }, listOf("جديد")).size)
    }

    @Test fun storeIsEncryptedOnDiskAndRoundTrips() {
        val f = File.createTempFile("mem", ".bin")
        f.delete()
        val store = MemoryStore(f, xor)
        assertEquals(Memory(), store.read())
        store.write(Memory(true, listOf("بيحب البحر"), "2026-12-01"))
        assertFalse("plain text must not be on disk", String(f.readBytes(), Charsets.UTF_8).contains("البحر"))
        assertEquals(listOf("بيحب البحر"), store.read().items)
        store.clear()
        assertTrue(store.read().items.isEmpty())
    }

    @Test fun unreadableFileMeansEmptyMemory() {
        val f = File.createTempFile("mem", ".bin")
        f.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(Memory(), MemoryStore(f, xor).read())
    }
}
