package com.khadija.app.memory

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What Khadija remembers about the person between sessions: short notes the person can see and delete. */
data class Memory(val enabled: Boolean = true, val items: List<String> = emptyList(), val updated: String = "")

/** Pure helpers, unit-tested on the JVM. */
object MemoryCodec {
    const val MAX_ITEMS = 12
    private const val MAX_LEN = 200
    private val bullet = Regex("^\\s*(?:[-•*·]|\\d+[.)-])\\s*")
    private val empty = Regex("^(مفيش|لا يوجد|لا شيء|none|nothing)[.!]?$", RegexOption.IGNORE_CASE)

    /** Model output -> up to 5 clean notes. Only bulleted lines count, so stray chatter is ignored. */
    fun parseSummary(text: String): List<String> = text.lines()
        .filter { bullet.containsMatchIn(it) }
        .map { bullet.replace(it, "").trim().trim('"', '«', '»') }
        .filter { it.length in 3..MAX_LEN && !empty.matches(it) }
        .distinct()
        .take(5)

    /** Newest first, no near-duplicates, capped. */
    fun merge(old: List<String>, new: List<String>): List<String> {
        fun key(s: String) = s.replace(Regex("[\\s\\p{P}]+"), "").lowercase()
        val out = LinkedHashMap<String, String>()
        (new + old).forEach { s -> out.putIfAbsent(key(s), s) }
        return out.values.take(MAX_ITEMS)
    }

    fun toJson(m: Memory): String = JSONObject()
        .put("enabled", m.enabled).put("updated", m.updated).put("items", JSONArray(m.items)).toString()

    fun fromJson(s: String): Memory {
        val o = JSONObject(s)
        val a = o.optJSONArray("items") ?: JSONArray()
        return Memory(o.optBoolean("enabled", true), (0 until a.length()).map { a.getString(it) }, o.optString("updated", ""))
    }
}

/** Encrypts and decrypts bytes. On Android: KeystoreCrypto. In tests: anything reversible. */
interface Crypto {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(data: ByteArray): ByteArray
}

/** Memory stored encrypted in the app's private files. A file that cannot be decrypted is treated as empty. */
class MemoryStore(private val file: File, private val crypto: Crypto) {
    fun read(): Memory = try {
        if (!file.exists()) Memory() else MemoryCodec.fromJson(String(crypto.decrypt(file.readBytes()), Charsets.UTF_8))
    } catch (_: Exception) {
        Memory()
    }

    fun write(m: Memory) {
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(crypto.encrypt(MemoryCodec.toJson(m).toByteArray(Charsets.UTF_8)))
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    fun clear() {
        file.delete()
    }
}
