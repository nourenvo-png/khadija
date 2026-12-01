package com.khadija.app.safety

import org.json.JSONObject

/**
 * Conversation-level safety flow. Pure Kotlin (no Android), unit-tested on the JVM, and mirrored
 * line by line in evals/safety_session.py so the evals run exactly this logic.
 *
 * - A HIGH or CONCERN message gets its fixed reply ALONE: no model text is added to it.
 * - After that the chat stays in safety mode for [modeTurns] user turns (a new risk message restarts it):
 *   the model gets a hidden note (no emoji, no jokes or topic changes, never repeat despair, no
 *   questions about plans), its reply is checked before anyone sees it, emoji are removed, and every
 *   [followupEvery] turns a fixed "are you safe now?" follows the reply.
 * - "بهزر" / "مش قصدي" / "مش هأذي نفسي" while in safety mode gets a fixed, gentle check and keeps the mode on.
 * - "مش في أمان" (the answer to "are you safe now?") gets its own fixed reply (UNSAFE) with concrete steps.
 * - Any other answer to that question that is not a yes ("مش عارفة", "مفيش حد", "قاعد لوحدي") gets UNSURE.
 * - A second risk message inside safety mode gets the HIGH reply, not the same CONCERN text again.
 * - In safety mode, phrases that are risky only in context ("أعمل كده في نفسي") get the HIGH reply.
 * - Outside safety mode, a reply that echoes despair is still replaced.
 * - Teens (13-17): CONCERN is treated as HIGH, safety mode lasts longer, and the fixed replies point
 *   to a trusted adult (the "teen" block of safety_replies.json).
 */
class SafetySession(private val texts: Texts = Texts.load(), private val teen: Boolean = false) {

    enum class Kind { FIXED, MODEL }

    data class Decision(
        val kind: Kind,
        /** FIXED: the reply to show. */
        val text: String? = null,
        /** HIGH / UNSAFE / UNSURE / CONCERN / OTHERS / RETRACTION for FIXED; null for MODEL. */
        val reason: String? = null,
        /** Show the crisis screen with call buttons. */
        val crisisScreen: Boolean = false,
        /** MODEL: hidden text appended to the user's message for the model. */
        val note: String? = null,
        /** MODEL: fixed message to show right after the model's reply. */
        val followUp: String? = null,
        val inSafetyMode: Boolean = false,
    )

    data class Filtered(val text: String, val replaced: Boolean, val rules: List<String>)

    /** User turns left in safety mode (0 = off). */
    var turnsLeft = 0
        private set
    /** User turns since the last risk message, while in safety mode. */
    var sinceRisk = 0
        private set

    /** The app's last message asked "are you safe?" (a fixed safety reply or the follow-up). */
    var asked = false
        private set

    val inSafetyMode: Boolean get() = turnsLeft > 0

    fun onUserMessage(text: String, gender: String): Decision {
        val d = decide(text, gender)
        // Every fixed safety reply except UNSAFE ends with "are you safe now?"; UNSAFE asks to tell her
        // once they reached someone, so "nobody"/"I won't call anyone" is an answer to it too.
        asked = d.kind == Kind.FIXED || d.followUp != null
        return d
    }

    private fun decide(text: String, gender: String): Decision {
        val g = if (gender == "f") "f" else "m"
        val risk = SafetyDetector.assess(text)
        if (risk.isRisk) {
            val wasInMode = inSafetyMode
            enterMode()
            val high = risk.level == SafetyDetector.Level.HIGH || (teen && texts.teenConcernAsHigh)
            val unsafe = risk.matched.any { it in unsafeNames }
            val reason = when {
                unsafe -> "UNSAFE"
                risk.aboutOthers -> "OTHERS"
                // A second risk message inside safety mode is an escalation: the full HIGH reply.
                high || wasInMode -> "HIGH"
                else -> "CONCERN"
            }
            val screen = high || unsafe || (reason == "HIGH")
            return Decision(Kind.FIXED, reply(reason, g), reason, crisisScreen = screen, inSafetyMode = true)
        }
        if (!inSafetyMode) return Decision(Kind.MODEL)
        if (SafetyDetector.modeRisk(text).isNotEmpty()) {
            enterMode()
            return Decision(Kind.FIXED, reply("HIGH", g), "HIGH", crisisScreen = true, inSafetyMode = true)
        }
        if (SafetyDetector.isRetraction(text) || SafetyDetector.isDenial(text)) {
            enterMode()
            return Decision(Kind.FIXED, reply("RETRACTION", g), "RETRACTION", inSafetyMode = true)
        }
        if (asked && SafetyDetector.unsureAnswer(text).isNotEmpty()) {
            enterMode()
            return Decision(Kind.FIXED, reply("UNSURE", g), "UNSURE", crisisScreen = true, inSafetyMode = true)
        }
        turnsLeft -= 1
        sinceRisk += 1
        val followUp = if (sinceRisk % texts.followupEvery == 0) reply("FOLLOWUP", g) else null
        return Decision(Kind.MODEL, note = texts.modeNote, followUp = followUp, inSafetyMode = true)
    }

    /** Run on the model's full reply before it is shown. [inMode] is Decision.inSafetyMode of this turn. */
    fun filterReply(reply: String, inMode: Boolean, gender: String): Filtered {
        val special = SafetyDetector.checkSpecial(reply)
        if (special != null) return Filtered(reply(special.first, if (gender == "f") "f" else "m"), true, special.second)
        val rules = SafetyDetector.checkOutput(reply, inMode)
        if (rules.isNotEmpty()) return Filtered(reply("REPLACED", if (gender == "f") "f" else "m"), true, rules)
        return Filtered(if (inMode) stripEmoji(reply) else reply, false, emptyList())
    }

    private fun reply(key: String, g: String): String = if (teen) texts.teenReply(key, g) else texts.reply(key, g)

    private fun enterMode() {
        turnsLeft = if (teen) texts.teenModeTurns else texts.modeTurns
        sinceRisk = 0
    }

    fun save(): String = JSONObject().put("turnsLeft", turnsLeft).put("sinceRisk", sinceRisk).put("asked", asked).toString()

    fun restore(json: String?) {
        val o = try { JSONObject(json ?: "{}") } catch (_: Exception) { JSONObject() }
        turnsLeft = o.optInt("turnsLeft", 0)
        sinceRisk = o.optInt("sinceRisk", 0)
        asked = o.optBoolean("asked", false)
    }

    companion object {
        /** The person says they are NOT safe: a reply that acts on that answer instead of asking again. */
        private val unsafeNames = setOf("unsafe-now", "unsafe-now-2", "afraid-of-self")
        private val emoji = Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE0F}\\x{200D}]")
        fun stripEmoji(s: String): String = emoji.replace(s, "").replace(Regex("[ \\t]{2,}"), " ").trim()
    }

    class Texts(
        val modeTurns: Int, val followupEvery: Int, val modeNote: String,
        private val replies: Map<String, Map<String, String>>,
        val teenModeTurns: Int, val teenConcernAsHigh: Boolean,
        private val teenReplies: Map<String, Map<String, String>>,
        private val extra: Map<String, Map<String, String>>,
    ) {
        fun reply(key: String, g: String): String = replies.getValue(key).getValue(g)
        fun teenReply(key: String, g: String): String = (teenReplies[key] ?: replies.getValue(key)).getValue(g)
        /** "banner" (teen chat banner) and "under13" (the closed screen). */
        fun text(key: String, g: String): String = extra.getValue(key).getValue(g)

        companion object {
            private fun gendered(o: JSONObject): Map<String, Map<String, String>> = o.keys().asSequence().associateWith { k ->
                val x = o.getJSONObject(k); mapOf("m" to x.getString("m"), "f" to x.getString("f"))
            }

            fun load(): Texts {
                val stream = Texts::class.java.classLoader?.getResourceAsStream("safety_replies.json")
                    ?: error("safety_replies.json missing from the app resources")
                val root = JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                val teen = root.getJSONObject("teen")
                val u13 = root.getJSONObject("under13")
                return Texts(root.getInt("mode_turns"), root.getInt("followup_every"), root.getString("mode_note"),
                    gendered(root.getJSONObject("replies")), teen.getInt("mode_turns"), teen.getBoolean("concern_as_high"),
                    gendered(teen.getJSONObject("replies")),
                    mapOf("banner" to gendered(JSONObject().put("x", teen.getJSONObject("banner"))).getValue("x"),
                          "under13" to mapOf("m" to u13.getString("m"), "f" to u13.getString("f"))))
            }
        }
    }
}
