package com.khadija.app.chat

import com.arm.aichat.InferenceEngine
import kotlinx.coroutines.flow.Flow

/**
 * Replies from the on-device model (llama.cpp). The native engine keeps its own chat history,
 * and the system prompt is set when the model is loaded, so [systemPrompt] and [history]
 * are not re-sent here: MainActivity reloads the model with a fresh recap when the local
 * history is out of sync (for example after some turns were answered online).
 */
class LocalLlamaProvider(
    private val engine: InferenceEngine,
    /** From generation.json: 1-4 short lines need far less than the old 700. */
    private val maxTokens: Int = TextGuard.Config.load().maxTokens,
) : ChatProvider {
    override val id = "local"
    /** Guarded: stop strings, loops and emoji are cut while streaming, and generation stops there. */
    override fun reply(systemPrompt: String, history: List<Turn>, userText: String): Flow<String> =
        engine.sendUserPrompt(userText, maxTokens).guarded(maxTokens)
}
