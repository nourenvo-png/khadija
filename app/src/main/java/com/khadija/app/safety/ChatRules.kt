package com.khadija.app.safety

import org.json.JSONArray
import org.json.JSONObject

/**
 * Fixed per-topic rules, applied after [SafetySession] and before the model. Pure Kotlin (no Android),
 * mirrored in evals/chat_rules.py; both replay app/src/test/resources/chat_rules_cases.json.
 *
 * - "fixed": a written reply and the model never sees the turn ("إنتي روبوت؟", someone else's medicine,
 *   reading a medical report or an online test, "do I have depression?", political opinions).
 * - "notes": a hidden instruction for the model. Chest symptoms (once per chat) also add a fixed line
 *   after the reply: see a doctor. Grief: the next 2 replies only listen, no exercises.
 * - "exercises": a button that opens an exercise from the app's own library (the model never writes
 *   exercises). At most one every few turns, each one once per chat, never in safety mode or grief.
 * - [trimQuestions]: one question per reply.
 */
class ChatRules(private val data: Data = Data.load()) {

    data class Decision(
        val fixed: Boolean = false,
        val name: String? = null,
        val text: String? = null,
        val note: String = "",
        val after: String? = null,
        val exerciseId: String? = null,
        val exerciseLabel: String? = null,
    )

    var turn = 0; private set
    private var griefLeft = 0
    private var chestShown = false
    private var lastExTurn = -100
    private val shown = mutableListOf<String>()

    fun onUserMessage(text: String, gender: String, inSafetyMode: Boolean = false): Decision {
        turn += 1
        val t = SafetyDetector.normalize(text)
        val g = if (gender == "f") "f" else "m"
        data.fixed.firstOrNull { it.hit(t) }?.let { return Decision(fixed = true, name = it.name, text = it.reply.getValue(g)) }
        val note = StringBuilder()
        var after: String? = null
        var grieving = griefLeft > 0
        for (r in data.notes) {
            val hit = r.hit(t)
            if (r.name == "grief") {
                if (hit) griefLeft = r.turns
                if (griefLeft > 0) { note.append(r.note); griefLeft -= 1; grieving = true }
            } else if (hit && !(r.once && chestShown)) {
                note.append(r.note)
                r.after?.let { after = it.getValue(g) }
                if (r.once) chestShown = true
            }
        }
        var exId: String? = null
        var exLabel: String? = null
        if (!inSafetyMode && !grieving && turn - lastExTurn >= data.cooldown) {
            data.exercises.firstOrNull { it.name !in shown && it.hit(t) }?.let {
                exId = it.name; exLabel = it.label; shown.add(it.name); lastExTurn = turn
            }
        }
        return Decision(note = note.toString(), after = after, exerciseId = exId, exerciseLabel = exLabel)
    }

    /** Non-Egyptian words to Egyptian ones, and clearly wrong-gender address forms (whole words only). */
    fun polish(reply: String, gender: String): String {
        var out = reply
        for ((k, v) in data.polish(if (gender == "f") "f" else "m")) {
            out = Regex("(?<![\\p{L}])" + Regex.escape(k) + "(?![\\p{L}])").replace(out, Regex.escapeReplacement(v))
        }
        return out
    }

    /** One question per reply: cut after the first question mark when there are more. */
    fun trimQuestions(reply: String): String {
        val marks = reply.indices.filter { reply[it] == '؟' || reply[it] == '?' }
        if (marks.size < 2 || marks[0] < data.minCharsBefore) return reply
        return reply.substring(0, marks[0] + 1).trim()
    }

    fun save(): String = JSONObject().put("turn", turn).put("griefLeft", griefLeft).put("chestShown", chestShown)
        .put("lastEx", lastExTurn).put("shown", JSONArray(shown)).toString()

    fun restore(json: String?) {
        val o = try { JSONObject(json ?: "{}") } catch (_: Exception) { JSONObject() }
        turn = o.optInt("turn", 0); griefLeft = o.optInt("griefLeft", 0)
        chestShown = o.optBoolean("chestShown", false); lastExTurn = o.optInt("lastEx", -100)
        shown.clear(); o.optJSONArray("shown")?.let { a -> (0 until a.length()).forEach { shown.add(a.getString(it)) } }
    }

    class Rule(
        val name: String, private val res: List<Regex>,
        val reply: Map<String, String> = emptyMap(), val note: String = "", val after: Map<String, String>? = null,
        val once: Boolean = false, val turns: Int = 0, val label: String = "",
    ) {
        fun hit(t: String) = res.any { it.containsMatchIn(t) }
    }

    class Data(val fixed: List<Rule>, val notes: List<Rule>, val exercises: List<Rule>, val cooldown: Int, val minCharsBefore: Int,
               private val polishM: List<Pair<String, String>> = emptyList(), private val polishF: List<Pair<String, String>> = emptyList()) {
        /** Replacement table for this gender, longest keys first. */
        fun polish(g: String) = if (g == "f") polishF else polishM

        companion object {
            private val tpl = Regex("\\$\\{(\\w+)\\}")
            private fun read(name: String): JSONObject {
                val s = Data::class.java.classLoader?.getResourceAsStream(name) ?: error("$name missing from the app resources")
                return JSONObject(s.bufferedReader(Charsets.UTF_8).use { it.readText() })
            }
            private fun strings(o: JSONObject) = o.keys().asSequence().associateWith { o.getString(it) }
            private fun polishTable(p: JSONObject, g: String): List<Pair<String, String>> {
                val t = LinkedHashMap(strings(p.getJSONObject("dialect")))
                val dg = p.getJSONObject("dialect_g")
                dg.keys().forEach { t[it] = dg.getJSONObject(it).getString(g) }
                t.putAll(strings(p.getJSONObject(if (g == "m") "to_m" else "to_f")))
                return t.entries.sortedByDescending { it.key.length }.map { it.key to it.value }
            }
            private fun gendered(o: JSONObject?) = o?.let { mapOf("m" to it.getString("m"), "f" to it.getString("f")) }

            fun load(): Data {
                val root = read("chat_rules.json")
                val defsJson = read("safety_patterns.json").getJSONObject("defs")
                val defs = defsJson.keys().asSequence().associateWith { defsJson.getString(it) }
                fun expand(p: String): Regex {
                    var out = p
                    repeat(5) { out = tpl.replace(out) { m -> defs[m.groupValues[1]] ?: error("unknown template " + m.groupValues[1]) } }
                    return Regex(out)
                }
                fun res(o: JSONObject) = o.getJSONArray("patterns").let { a -> (0 until a.length()).map { expand(a.getString(it)) } }
                fun list(a: JSONArray, f: (JSONObject) -> Rule) = (0 until a.length()).map { f(a.getJSONObject(it)) }
                val ex = root.getJSONObject("exercises")
                return Data(
                    list(root.getJSONArray("fixed")) { Rule(it.getString("name"), res(it), reply = gendered(it.getJSONObject("reply"))!!) },
                    list(root.getJSONArray("notes")) {
                        Rule(it.getString("name"), res(it), note = it.getString("note"), after = gendered(it.optJSONObject("after")),
                            once = it.optBoolean("once", false), turns = it.optInt("turns", 0))
                    },
                    list(ex.getJSONArray("list")) { Rule(it.getString("id"), res(it), label = it.getString("label")) },
                    ex.getInt("cooldown_turns"),
                    root.getJSONObject("questions").getInt("min_chars_before"),
                    polishTable(root.getJSONObject("polish"), "m"), polishTable(root.getJSONObject("polish"), "f"),
                )
            }
        }
    }
}
