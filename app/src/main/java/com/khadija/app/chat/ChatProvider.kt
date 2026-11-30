package com.khadija.app.chat

import kotlinx.coroutines.flow.Flow

/** One visible message of the conversation. role is "user" or "assistant". */
data class Turn(val role: String, val content: String)

/** Why a provider could not answer. The router uses it to decide on falling back to the local model. */
class ProviderException(val kind: Kind, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Kind {
        /** No network, timeout, DNS: try again later, use the local model now. */
        OFFLINE,
        /** The daily allowance on the proxy (or upstream) is used up: stay local until tomorrow. */
        QUOTA,
        /** Wrong proxy token or URL: needs the user to fix settings. */
        AUTH,
        /** Anything else from the server side. */
        SERVER
    }
}

/**
 * A source of Khadija's replies. The safety filter runs BEFORE any provider is called,
 * so providers only ever see messages that passed it (or CONCERN messages with the safety note).
 */
interface ChatProvider {
    val id: String

    /**
     * Stream the reply to [userText].
     * @param systemPrompt persona + context (mood, tests, recap)
     * @param history the visible conversation, oldest first, already ending with the user's turn
     */
    fun reply(systemPrompt: String, history: List<Turn>, userText: String): Flow<String>
}
