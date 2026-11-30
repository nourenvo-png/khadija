package com.khadija.app.chat

/** Which provider answers the next message. Offline is the default; online needs every condition. */
object Routing {
    fun useOnline(
        enabled: Boolean,
        consent: Boolean,
        endpoint: String,
        hasToken: Boolean,
        quotaExhaustedDay: String?,
        today: String,
    ): Boolean = enabled && consent && endpoint.startsWith("https://") && hasToken && quotaExhaustedDay != today
}
