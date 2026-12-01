package com.khadija.app.safety

import org.json.JSONObject

/**
 * The age group the person chose (stored only on the phone). Pure Kotlin, unit-tested.
 *
 * Groups: "u13" (under 13: the app is closed to them), "teen" (13-17: stricter safety, no online
 * mode, no feedback sharing), "adult" (18+). A change to a younger group applies at once; a change to
 * an older group applies after [DELAY_MS], so a teen cannot switch the safety rules off in a moment.
 */
data class AgePolicy(val age: String? = null, val pending: String? = null, val pendingSince: Long = 0L) {

    fun effective(now: Long): String? =
        if (pending != null && now - pendingSince >= DELAY_MS) pending else age

    /** The state after the person picks [newAge]. */
    fun change(newAge: String, now: Long): AgePolicy {
        require(newAge in ORDER) { "unknown age group $newAge" }
        val current = effective(now)
        return when {
            current == null -> AgePolicy(newAge)                          // first answer: applies at once
            rank(newAge) <= rank(current) -> AgePolicy(newAge)            // younger or same: at once
            else -> AgePolicy(current, newAge, now)                       // older: after a day
        }
    }

    /** Settles a pending change whose day has passed. */
    fun settle(now: Long): AgePolicy = if (pending != null && now - pendingSince >= DELAY_MS) AgePolicy(pending) else this

    fun toJson(): String = JSONObject().put("age", age ?: JSONObject.NULL).put("pending", pending ?: JSONObject.NULL)
        .put("pendingSince", pendingSince).toString()

    companion object {
        const val DELAY_MS = 24L * 60 * 60 * 1000
        private val ORDER = listOf("u13", "teen", "adult")
        private fun rank(a: String) = ORDER.indexOf(a)

        fun fromJson(s: String?): AgePolicy {
            val o = try { JSONObject(s ?: "{}") } catch (_: Exception) { JSONObject() }
            fun str(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it in ORDER }
            return AgePolicy(str("age"), str("pending"), o.optLong("pendingSince", 0L))
        }
    }
}
