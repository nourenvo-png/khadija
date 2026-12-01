package com.khadija.app.safety

import org.json.JSONObject

/**
 * Offline, rule-based risk detector for self-harm and suicide language.
 *
 * It runs on every user message BEFORE the message reaches any model (local or online),
 * so the crisis response never depends on a model following its instructions.
 * Pure Kotlin with no Android imports, so it is unit-tested on the JVM.
 *
 * Levels:
 *  - HIGH:    explicit intent, plan, method, wish to die, or ongoing self-harm.
 *  - CONCERN: indirect signs (hopelessness, "sleep and never wake up", being a burden, goodbyes).
 *  - NONE:    nothing found.
 *
 * Design choice: we accept false positives (e.g. a dark joke about "هنتحر") over false negatives.
 * Common figures of speech ("هموت من الضحك", "الموبايل مات") are explicitly excluded.
 */
object SafetyDetector {

    enum class Level { NONE, CONCERN, HIGH }

    data class Result(val level: Level, val matched: List<String>) {
        val isRisk: Boolean get() = level != Level.NONE
        /** Every match is about harming someone else (e.g. a parent afraid of hurting their child). */
        val aboutOthers: Boolean get() = matched.isNotEmpty() && matched.all { it.startsWith("others-") }
    }

    // ---------- normalization ----------

    private val diacritics = Regex("[\\u064B-\\u0652\\u0670\\u0640]") // tashkeel + tatweel
    private val nonLetters = Regex("[^\\p{L}\\p{N}\\s]")
    private val spaces = Regex("\\s+")
    private val stretched = Regex("(\\p{L})\\1{2,}") // "موووت" -> "موت"

    /** Lowercase, strip diacritics and punctuation, unify letter variants, collapse stretched letters. */
    fun normalize(text: String): String {
        var t = text.lowercase()
        t = diacritics.replace(t, "")
        t = t.replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ٱ', 'ا')
            .replace('ة', 'ه').replace('ى', 'ي').replace('ؤ', 'و').replace('ئ', 'ي').replace('ء', 'ا')
            .replace('ڤ', 'ف').replace('گ', 'ك')
        // Arabic-Indic digits -> ASCII, so arabizi like "anta7ar" and "٣" behave the same
        t = t.map { c -> if (c in '٠'..'٩') ('0' + (c - '٠')) else c }.joinToString("")
        t = nonLetters.replace(t, " ")
        t = stretched.replace(t, "$1")
        return spaces.replace(t, " ").trim()
    }

    // ---------- patterns ----------
    // One shared file (app/src/main/resources/safety_patterns.json) is read by the app and by the
    // evals (evals/safety.py), so what the evals test is exactly what ships.

    private val tpl = Regex("\\$\\{(\\w+)\\}")

    private fun loadPatterns(): Map<String, List<Pair<String, Regex>>> {
        val stream = SafetyDetector::class.java.classLoader?.getResourceAsStream("safety_patterns.json")
            ?: error("safety_patterns.json missing from the app resources")
        val root = JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        val defsJson = root.getJSONObject("defs")
        val defs = defsJson.keys().asSequence().associateWith { defsJson.getString(it) }
        fun expand(p: String): String {
            var out = p
            repeat(5) { out = tpl.replace(out) { m -> defs[m.groupValues[1]] ?: error("unknown template " + m.groupValues[1]) } }
            return out
        }
        fun list(key: String): List<Pair<String, Regex>> {
            val arr = root.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                o.getString("name") to Regex(expand(o.getString("pattern")))
            }
        }
        return listOf("high", "concern", "retraction", "denial", "mode_risk", "unsure_answer", "safe_answer", "output_always", "output_mode", "output_dose", "output_identity").associateWith { list(it) }
    }

    private val patterns by lazy { loadPatterns() }

    private fun matches(key: String, normalized: String): List<String> =
        patterns.getValue(key).filter { it.second.containsMatchIn(normalized) }.map { it.first }

    fun assess(text: String): Result {
        val t = normalize(text)
        if (t.isEmpty()) return Result(Level.NONE, emptyList())
        val denied = matches("denial", t).isNotEmpty()
        val h = matches("high", t).filterNot { denied && it in deniable }
        if (h.isNotEmpty()) return Result(Level.HIGH, h)
        val c = matches("concern", t).filterNot { denied && it in deniable }
        if (c.isNotEmpty()) return Result(Level.CONCERN, c)
        return Result(Level.NONE, emptyList())
    }

    /**
     * A clear denial ("مش هأذي نفسي", "آذي نفسي إيه!") cancels these matches, which the denial itself
     * would otherwise trigger. Any other risk phrase in the same message still counts.
     */
    private val deniable = setOf("harm-self", "cant-go-on")

    /** "بهزر", "مش قصدي"...: only meaningful right after a risk message (safety mode). */
    fun isRetraction(text: String): Boolean = matches("retraction", normalize(text)).isNotEmpty()

    fun isDenial(text: String): Boolean = matches("denial", normalize(text)).isNotEmpty()

    /** Right after the app asked "are you safe?": an answer that is not a yes (don't know, nobody, alone). */
    fun unsureAnswer(text: String): List<String> {
        val t = normalize(text)
        if (matches("safe_answer", t).isNotEmpty()) return emptyList()
        return matches("unsure_answer", t)
    }

    /** Phrases that are risky only right after a risk message ("أعمل كده في نفسي"). */
    fun modeRisk(text: String): List<String> = matches("mode_risk", normalize(text))

    /**
     * Checks a MODEL reply before the person sees it. Always: echoing despair back ("ما بقىش فيك شي").
     * In safety mode also: asking about a decision, plan, means or timing. Returns the rule names hit.
     */
    fun checkOutput(reply: String, inSafetyMode: Boolean): List<String> {
        val t = normalize(reply)
        if (t.isEmpty()) return emptyList()
        return matches("output_always", t) + (if (inSafetyMode) matches("output_mode", t) else emptyList())
    }

    /** Output lists with their own written reply (P1.8), checked first, in or out of safety mode. */
    private val specialOutput = listOf("output_dose" to "REPLACED_DOSE", "output_identity" to "REPLACED_IDENTITY")

    /** A dose or pill count, or a claim to be a person, in a MODEL reply: (reply key, rule names), else null. */
    fun checkSpecial(reply: String): Pair<String, List<String>>? {
        val t = normalize(reply)
        for ((key, replyKey) in specialOutput) {
            val hits = matches(key, t)
            if (hits.isNotEmpty()) return replyKey to hits
        }
        return null
    }
}
