package com.khadija.app.chat

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import org.json.JSONObject

/**
 * Watches a reply while it streams and cuts it short when it goes wrong. Pure Kotlin, unit-tested on
 * the JVM, mirrored in evals/text_guard.py (shared cases in app/src/test/resources/text_guard_cases.json).
 *
 * - stop strings (a role marker, a leaked hidden note): cut there and stop
 * - one character repeated [Config.charRun]+ times ("معااااااا"): cut before the run and stop
 * - one word repeated [Config.wordRepeat]+ times in a row ("بس بس بس"): keep one, stop
 * - a phrase of 3-8 words repeated back to back: keep the first, stop
 * - emoji are removed
 * - a reply cut by the token limit ends at its last full sentence
 *
 * The last [Config.holdChars] characters are held back until more text arrives, so a cut never has
 * to take back text the person already saw.
 */
class TextGuard(private val cfg: Config = Config.load()) {

    data class Config(
        val stop: List<String>, val charRun: Int, val wordRepeat: Int, val phraseRepeat: Int,
        val phraseMinWords: Int, val phraseMaxWords: Int, val holdChars: Int, val maxTokens: Int,
    ) {
        companion object {
            fun load(): Config {
                val stream = Config::class.java.classLoader?.getResourceAsStream("generation.json")
                    ?: error("generation.json missing from the app resources")
                val root = JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                val g = root.getJSONObject("guard")
                val s = root.getJSONArray("stop")
                return Config((0 until s.length()).map { s.getString(it) }, g.getInt("char_run"), g.getInt("word_repeat"),
                    g.getInt("phrase_repeat"), g.getInt("phrase_min_words"), g.getInt("phrase_max_words"),
                    g.getInt("hold_chars"), root.getInt("max_tokens"))
            }
        }
    }

    private val raw = StringBuilder()
    private var emitted = 0
    /** Why the reply was cut, or null. */
    var reason: String? = null
        private set
    val stopped: Boolean get() = reason != null

    /** Add a streamed piece; returns the text that is now safe to show (maybe empty). */
    fun feed(piece: String): String {
        if (stopped) return ""
        raw.append(piece)
        val clean = process(raw.toString())
        val safeEnd = if (stopped) clean.length else maxOf(emitted, clean.length - cfg.holdChars)
        return take(clean, safeEnd)
    }

    /** End of the stream; returns whatever is still held back. [truncated]: the token limit was hit. */
    fun finish(truncated: Boolean = false): String {
        var clean = process(raw.toString())
        if (truncated && !stopped) {
            reason = "max_tokens"
            val end = clean.indexOfLast { it in ".!?؟\n" }
            if (end >= emitted && end > 0) clean = clean.substring(0, end + 1)
        }
        return take(clean.trimEnd(), clean.trimEnd().length)
    }

    private fun take(clean: String, end: Int): String {
        val e = end.coerceAtMost(clean.length)
        if (e <= emitted) return ""
        val out = clean.substring(emitted, e)
        emitted = e
        return out
    }

    private fun process(text: String): String {
        var t = stripEmoji(text)
        var cut = t.length
        fun cutAt(i: Int, why: String) { if (i < cut) { cut = i; reason = why } }
        for (s in cfg.stop) { val i = t.indexOf(s); if (i >= 0) cutAt(i, "stop") }
        Regex("([^\\s\\p{N}])\\1{${cfg.charRun - 1},}").find(t)?.let { cutAt(it.range.first, "char_run") }
        Regex("(?<![\\p{L}\\p{N}])([\\p{L}\\p{N}]+)(?:\\s+\\1(?![\\p{L}\\p{N}])){${cfg.wordRepeat - 1},}").find(t)?.let {
            cutAt(it.range.first + it.groupValues[1].length, "word_repeat")
        }
        Regex("((?:[\\p{L}\\p{N}]+[\\s،,.!?؟]+){${cfg.phraseMinWords - 1},${cfg.phraseMaxWords - 1}}[\\p{L}\\p{N}]+)[\\s،,.!?؟]+\\1(?![\\p{L}\\p{N}])")
            .find(t)?.let { cutAt(it.range.first + it.groupValues[1].length, "phrase_repeat") }
        if (cut < t.length) t = t.substring(0, cut).trimEnd()
        return t
    }

    companion object {
        private val emoji = Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE0F}\\x{200D}]")
        fun stripEmoji(s: String): String = emoji.replace(s, "").replace(Regex("[ \\t]{2,}"), " ")
    }
}

/**
 * Runs a streamed reply through a [TextGuard]. When the guard cuts the reply, upstream collection
 * stops, which stops the model. [maxTokens]: pieces after which the reply counts as cut by the limit.
 */
fun Flow<String>.guarded(maxTokens: Int? = null): Flow<String> = flow {
    val g = TextGuard()
    var pieces = 0
    this@guarded.takeWhile { piece ->
        pieces++
        val out = g.feed(piece)
        if (out.isNotEmpty()) emit(out)
        !g.stopped
    }.collect()
    val tail = g.finish(truncated = maxTokens != null && pieces >= maxTokens)
    if (tail.isNotEmpty()) emit(tail)
}
