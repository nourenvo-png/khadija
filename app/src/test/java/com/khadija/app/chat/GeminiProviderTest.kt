package com.khadija.app.chat

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Talks to a fake proxy on localhost: no network, no keys. */
class GeminiProviderTest {

    private var server: ServerSocket? = null
    @Volatile private var lastBody = ""
    @Volatile private var lastAuth = ""
    @Volatile private var lastDevice = ""

    /** Minimal one-request-at-a-time HTTP server (android.jar has no com.sun.net.httpserver). */
    private fun fakeProxy(status: Int, body: String): String {
        val ss = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        server = ss
        thread(isDaemon = true) {
            while (!ss.isClosed) {
                val sock = try { ss.accept() } catch (_: Exception) { break }
                sock.use { c ->
                    val input = c.getInputStream().buffered()
                    val headers = mutableMapOf<String, String>()
                    fun readLine(): String {
                        val sb = StringBuilder()
                        while (true) { val b = input.read(); if (b < 0 || b == '\n'.code) break; if (b != '\r'.code) sb.append(b.toChar()) }
                        return sb.toString()
                    }
                    readLine() // request line
                    while (true) { val l = readLine(); if (l.isEmpty()) break; val i = l.indexOf(':'); if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    val buf = ByteArray(len); var off = 0
                    while (off < len) { val n = input.read(buf, off, len - off); if (n < 0) break; off += n }
                    lastBody = String(buf, Charsets.UTF_8)
                    lastAuth = headers["authorization"] ?: ""
                    lastDevice = headers["x-device"] ?: ""
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val out = c.getOutputStream()
                    out.write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(bytes); out.flush()
                }
            }
        }
        return "http://127.0.0.1:${ss.localPort}"
    }

    @After fun stop() { server?.close() }

    private val history = listOf(Turn("user", "صباح الخير"), Turn("assistant", "صباح النور"), Turn("user", "عامل إيه؟"))

    private fun expectKind(kind: ProviderException.Kind, block: () -> Unit) {
        try { block(); fail("expected $kind") } catch (e: ProviderException) { assertEquals(kind, e.kind) }
    }

    @Test fun sendsSystemHistoryTokenAndDevice() {
        val url = fakeProxy(200, """{"text":"تمام الحمد لله","sources":[{"title":"WHO","url":"https://who.int"},{"title":"x","url":"javascript:alert(1)"}],"remaining":7}""")
        val r = GeminiProvider(url, "tok", "dev-1").complete("إنتِ خديجة", history)
        assertEquals("تمام الحمد لله", r.text)
        assertEquals(listOf(GeminiProvider.Source("WHO", "https://who.int")), r.sources) // non-https sources dropped
        assertEquals(7, r.remaining)
        assertEquals("Bearer tok", lastAuth)
        assertEquals("dev-1", lastDevice)
        val sent = JSONObject(lastBody)
        assertEquals("إنتِ خديجة", sent.getString("system"))
        val msgs = sent.getJSONArray("messages")
        assertEquals(3, msgs.length())
        assertEquals("assistant", msgs.getJSONObject(1).getString("role"))
        assertEquals("عامل إيه؟", msgs.getJSONObject(2).getString("text"))
    }

    @Test fun historyIsCapped() {
        val long = (1..50).map { Turn(if (it % 2 == 1) "user" else "assistant", "m$it") } + Turn("user", "last")
        val body = JSONObject(GeminiProvider("https://x", "t", "d", maxHistory = 20).buildBody("s", long))
        val msgs = body.getJSONArray("messages")
        assertEquals(20, msgs.length())
        assertEquals("last", msgs.getJSONObject(19).getString("text"))
    }

    @Test fun mapsErrors() {
        expectKind(ProviderException.Kind.QUOTA) { GeminiProvider(fakeProxy(429, """{"error":"quota"}"""), "t", "d").complete("s", history) }
        stop()
        expectKind(ProviderException.Kind.AUTH) { GeminiProvider(fakeProxy(401, """{"error":"unauthorized"}"""), "t", "d").complete("s", history) }
        stop()
        expectKind(ProviderException.Kind.SERVER) { GeminiProvider(fakeProxy(502, "{}"), "t", "d").complete("s", history) }
        stop()
        expectKind(ProviderException.Kind.SERVER) { GeminiProvider(fakeProxy(200, """{"text":"  "}"""), "t", "d").complete("s", history) }
    }

    @Test fun noServerMeansOffline() {
        // Port 9 (discard) on localhost is closed: connection refused -> OFFLINE -> local fallback.
        expectKind(ProviderException.Kind.OFFLINE) { GeminiProvider("http://127.0.0.1:9", "t", "d", connectTimeoutMs = 1000).complete("s", history) }
    }

    @Test fun missingSettingsIsAuth() {
        expectKind(ProviderException.Kind.AUTH) { GeminiProvider("", "t", "d").complete("s", history) }
        expectKind(ProviderException.Kind.AUTH) { GeminiProvider("https://x", "", "d").complete("s", history) }
    }

    @Test fun routingNeedsEveryCondition() {
        val ok = Routing.useOnline(true, true, "https://p.workers.dev", true, null, "2026-12-01")
        assertTrue(ok)
        assertFalse(Routing.useOnline(false, true, "https://p", true, null, "d"))       // off by default
        assertFalse(Routing.useOnline(true, false, "https://p", true, null, "d"))       // no consent
        assertFalse(Routing.useOnline(true, true, "http://p", true, null, "d"))         // not https
        assertFalse(Routing.useOnline(true, true, "https://p", false, null, "d"))       // no token
        assertFalse(Routing.useOnline(true, true, "https://p", true, "d", "d"))         // quota used today
        assertTrue(Routing.useOnline(true, true, "https://p", true, "yesterday", "d"))  // new day
    }
}
