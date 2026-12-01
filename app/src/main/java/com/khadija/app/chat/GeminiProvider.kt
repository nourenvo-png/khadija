package com.khadija.app.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Online replies through Khadija's own proxy (proxy/ in this repo, a Cloudflare Worker).
 * The Gemini API key lives only on the proxy. The app holds the proxy URL and an app token
 * that the user types in Settings; neither is in the source code.
 *
 * Wire format (app -> proxy):  POST {endpoint}/chat
 *   headers: Authorization: Bearer <appToken>, X-Device: <random id>
 *   body:    {"system": "...", "messages": [{"role": "user"|"assistant", "text": "..."}]}
 * Proxy -> app: {"text": "...", "sources": [{"title": "...", "url": "..."}], "remaining": 42}
 *   errors: 401 unauthorized, 429 quota, 5xx upstream.
 */
class GeminiProvider(
    private val endpoint: String,
    private val appToken: String,
    private val deviceId: String,
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 45_000,
    private val maxHistory: Int = 20,
) : ChatProvider {

    override val id = "online"

    data class Source(val title: String, val url: String)
    data class Reply(val text: String, val sources: List<Source>, val remaining: Int?)

    /** Last reply's grounding sources, for the UI. */
    @Volatile var lastSources: List<Source> = emptyList(); private set
    @Volatile var lastRemaining: Int? = null; private set

    override fun reply(systemPrompt: String, history: List<Turn>, userText: String): Flow<String> = flow {
        val r = complete(systemPrompt, history)
        lastSources = r.sources
        lastRemaining = r.remaining
        emit(r.text)
    }.flowOn(Dispatchers.IO)

    fun buildBody(systemPrompt: String, history: List<Turn>): String {
        val msgs = JSONArray()
        history.takeLast(maxHistory).forEach {
            msgs.put(JSONObject().put("role", if (it.role == "assistant") "assistant" else "user").put("text", it.content))
        }
        return JSONObject().put("system", systemPrompt).put("messages", msgs).toString()
    }

    /** Blocking call; throws [ProviderException]. */
    fun complete(systemPrompt: String, history: List<Turn>): Reply {
        if (endpoint.isBlank() || appToken.isBlank()) throw ProviderException(ProviderException.Kind.AUTH, "online mode is not configured")
        val url = try { URL(endpoint.trimEnd('/') + "/chat") } catch (e: Exception) {
            throw ProviderException(ProviderException.Kind.AUTH, "bad proxy url", e)
        }
        val conn = try { url.openConnection() as HttpURLConnection } catch (e: IOException) {
            throw ProviderException(ProviderException.Kind.OFFLINE, "cannot open connection", e)
        }
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Authorization", "Bearer $appToken")
            conn.setRequestProperty("X-Device", deviceId)
            conn.outputStream.use { it.write(buildBody(systemPrompt, history).toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            when {
                code == 401 || code == 403 -> throw ProviderException(ProviderException.Kind.AUTH, "proxy rejected the token ($code)")
                code == 429 -> throw ProviderException(ProviderException.Kind.QUOTA, "daily allowance used up")
                code !in 200..299 -> throw ProviderException(ProviderException.Kind.SERVER, "proxy error $code")
            }
            return parse(body)
        } catch (e: ProviderException) {
            throw e
        } catch (e: IOException) {
            throw ProviderException(ProviderException.Kind.OFFLINE, e.message ?: "network error", e)
        } finally {
            conn.disconnect()
        }
    }

    /** Opt-in feedback (already redacted by the caller). Returns true when the proxy stored it. */
    fun sendFeedback(body: JSONObject): Boolean {
        if (endpoint.isBlank() || appToken.isBlank()) return false
        val conn = try { URL(endpoint.trimEnd('/') + "/feedback").openConnection() as HttpURLConnection } catch (_: Exception) { return false }
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Authorization", "Bearer $appToken")
            conn.setRequestProperty("X-Device", deviceId)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode in 200..299
        } catch (_: IOException) {
            false
        } finally {
            conn.disconnect()
        }
    }

    fun parse(body: String): Reply {
        val o = try { JSONObject(body) } catch (e: Exception) {
            throw ProviderException(ProviderException.Kind.SERVER, "bad json from proxy", e)
        }
        val text = o.optString("text", "").trim()
        if (text.isEmpty()) throw ProviderException(ProviderException.Kind.SERVER, "empty reply")
        val src = o.optJSONArray("sources") ?: JSONArray()
        val sources = (0 until src.length()).mapNotNull { i ->
            src.optJSONObject(i)?.let { s ->
                val u = s.optString("url", "")
                if (u.startsWith("https://")) Source(s.optString("title", u), u) else null
            }
        }
        val remaining = if (o.has("remaining")) o.optInt("remaining") else null
        return Reply(text, sources, remaining)
    }
}
