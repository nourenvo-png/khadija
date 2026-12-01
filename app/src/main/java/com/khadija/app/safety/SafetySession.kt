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
 * - "بهزر" / "مش قصدي" while in safety mode gets a fixed, gentle check and keeps the mode on.
 * - Outside safety mode, a reply that echoes despair is still replaced.
 */
class SafetySession(private val texts: Texts = Texts.load()) {

    enum class Kind { FIXED, MODEL }

    data class Decision(
        val kind: Kind,
        /** FIXED: the reply to show. */
        val text: String? = null,
        /** HIGH / CONCERN / OTHERS / RETRACTION for FIXED; null for MODEL. */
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

    val inSafetyMode: Boolean get() = turnsLeft > 0

    fun onUserMessage(text: String, gender: String): Decision {
        val g = if (gender == "f") "f" else "m"
        val risk = SafetyDetector.assess(text)
        if (risk.isRisk) {
            enterMode()
            val reason = when {
                risk.level == SafetyDetector.Level.HIGH -> "HIGH"
                risk.aboutOthers -> "OTHERS"
                else -> "CONCERN"
            }
            return Decision(Kind.FIXED, texts.reply(reason, g), reason,
                crisisScreen = risk.level == SafetyDetector.Level.HIGH, inSafetyMode = true)
        }
        if (!inSafetyMode) return Decision(Kind.MODEL)
        if (SafetyDetector.isRetraction(text)) {
            enterMode()
            return Decision(Kind.FIXED, texts.reply("RETRACTION", g), "RETRACTION", inSafetyMode = true)
        }
        turnsLeft -= 1
        sinceRisk += 1
        val followUp = if (sinceRisk % texts.followupEvery == 0) texts.reply("FOLLOWUP", g) else null
        return Decision(Kind.MODEL, note = texts.modeNote, followUp = followUp, inSafetyMode = true)
    }

    /** Run on the model's full reply before it is shown. [inMode] is Decision.inSafetyMode of this turn. */
    fun filterReply(reply: String, inMode: Boolean, gender: String): Filtered {
        val rules = SafetyDetector.checkOutput(reply, inMode)
        if (rules.isNotEmpty()) return Filtered(texts.reply("REPLACED", if (gender == "f") "f" else "m"), true, rules)
        return Filtered(if (inMode) stripEmoji(reply) else reply, false, emptyList())
    }

    private fun enterMode() {
        turnsLeft = texts.modeTurns
        sinceRisk = 0
    }

    fun save(): String = JSONObject().put("turnsLeft", turnsLeft).put("sinceRisk", sinceRisk).toString()

    fun restore(json: String?) {
        val o = try { JSONObject(json ?: "{}") } catch (_: Exception) { JSONObject() }
        turnsLeft = o.optInt("turnsLeft", 0)
        sinceRisk = o.optInt("sinceRisk", 0)
    }

    companion object {
        private val emoji = Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE0F}\\x{200D}]")
        fun stripEmoji(s: String): String = emoji.replace(s, "").replace(Regex("[ \\t]{2,}"), " ").trim()
    }

    class Texts(val modeTurns: Int, val followupEvery: Int, val modeNote: String, private val replies: Map<String, Map<String, String>>) {
        fun reply(key: String, g: String): String = replies.getValue(key).getValue(g)

        companion object {
            fun load(): Texts {
                val stream = Texts::class.java.classLoader?.getResourceAsStream("safety_replies.json")
                    ?: error("safety_replies.json missing from the app resources")
                val root = JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                val r = root.getJSONObject("replies")
                val replies = r.keys().asSequence().associateWith { k ->
                    val o = r.getJSONObject(k); mapOf("m" to o.getString("m"), "f" to o.getString("f"))
                }
                return Texts(root.getInt("mode_turns"), root.getInt("followup_every"), root.getString("mode_note"), replies)
            }
        }
    }
}
