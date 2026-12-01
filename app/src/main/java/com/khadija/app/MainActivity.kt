package com.khadija.app

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.khadija.app.chat.GeminiProvider
import com.khadija.app.chat.LocalLlamaProvider
import com.khadija.app.chat.ProviderException
import com.khadija.app.chat.Routing
import com.khadija.app.chat.Turn
import com.khadija.app.memory.KeystoreCrypto
import com.khadija.app.memory.MemoryCodec
import com.khadija.app.memory.MemoryStore
import com.khadija.app.privacy.Redactor
import com.khadija.app.chat.guarded
import com.khadija.app.safety.AgePolicy
import com.khadija.app.safety.ChatRules
import com.khadija.app.safety.SafetySession
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Khadija: the whole interface is an offline web page (assets/index.html) shown in a WebView.
 * This activity gives the page a small bridge ("Android") to the on-device model:
 * download / pick a model file, load it with a system prompt, send a message, stop.
 * Every answer streams back to the page as events: window.khadijaEvent({...}).
 */
class MainActivity : ComponentActivity() {

    companion object {
        /** Asked at the end of a session; only bulleted lines are kept (MemoryCodec.parseSummary). */
        const val SUMMARY_PROMPT = "(طلب من التطبيق مش من المستخدم: اكتبي ملاحظات قصيرة تفتكريها للجلسة الجاية عن المستخدم: ظروفه المهمة، والحاجات أو التمارين اللي ساعدته. كل ملاحظة في سطر يبدأ بـ - ، بحد أقصى 5. متكتبيش أرقام تليفونات ولا عناوين. لو مفيش حاجة مهمة اكتبي: - مفيش)"
    }

    private lateinit var web: WebView
    private lateinit var engine: InferenceEngine
    private var genJob: Job? = null
    private var pollJob: Job? = null
    private var loadedKey: String? = null
    private var loadJob: Job? = null
    /** False once any turn was answered online: the local model then reloads with a fresh recap. */
    private var localInSync = true
    private val local by lazy { LocalLlamaProvider(engine) }
    private val deviceId: String by lazy {
        prefs.getString("deviceId", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("deviceId", it).apply() }
    }
    private val memory by lazy { MemoryStore(File(filesDir, "memory.bin"), KeystoreCrypto()) }
    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    private val prefs by lazy { getSharedPreferences("khadija", Context.MODE_PRIVATE) }

    private val modelFile: File get() = File(getExternalFilesDir(null) ?: filesDir, "model.gguf")

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) { emit("pick", "state" to "cancelled"); return@registerForActivityResult }
        copyPicked(uri)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = AiChat.getInferenceEngine(applicationContext)

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.webViewClient = object : WebViewClient() {
            // The page is local and offline. Never navigate anywhere else inside the app.
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean =
                !request.url.toString().startsWith("file:///android_asset/")
        }
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)

        ViewCompat.setOnApplyWindowInsetsListener(web) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        web.loadUrl("file:///android_asset/index.html")
        prefs.getLong("downloadId", -1L).takeIf { it >= 0 }?.let { watchDownload(it) }
    }

    override fun onDestroy() {
        genJob?.cancel()
        super.onDestroy()
    }

    // ---------- events to the page ----------
    private fun emit(type: String, vararg pairs: Pair<String, Any?>) {
        val o = JSONObject().put("type", type)
        for ((k, v) in pairs) o.put(k, v ?: JSONObject.NULL)
        val js = "window.khadijaEvent && window.khadijaEvent(" + JSONObject.quote(o.toString()) + ")"
        runOnUiThread { web.evaluateJavascript(js, null) }
    }

    // ---------- download ----------
    private fun startDownload(url: String) {
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        prefs.getLong("downloadId", -1L).takeIf { it >= 0 }?.let { dm.remove(it) }
        File(modelFile.path + ".part").delete()
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle("خديجة: تحميل العقل")
            .setDescription("مرة واحدة بس، وبعدها تشتغل من غير نت")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(this, null, "model.gguf.part")
            .setAllowedOverMetered(true)
        val id = dm.enqueue(req)
        prefs.edit().putLong("downloadId", id).apply()
        watchDownload(id)
    }

    private fun watchDownload(id: Long) {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch(Dispatchers.IO) {
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            while (isActive) {
                val c = dm.query(DownloadManager.Query().setFilterById(id))
                if (c == null || !c.moveToFirst()) {
                    c?.close(); prefs.edit().remove("downloadId").apply()
                    emit("download", "state" to "failed", "reason" to "missing"); break
                }
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                c.close()
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val part = File(modelFile.path + ".part")
                        modelFile.delete()
                        part.renameTo(modelFile)
                        prefs.edit().remove("downloadId").apply()
                        emit("download", "state" to "done", "bytes" to modelFile.length()); return@launch
                    }
                    DownloadManager.STATUS_FAILED -> {
                        prefs.edit().remove("downloadId").apply()
                        emit("download", "state" to "failed", "reason" to reason.toString()); return@launch
                    }
                    else -> emit("download", "state" to if (status == DownloadManager.STATUS_PAUSED) "paused" else "running",
                        "done" to done, "total" to total)
                }
                delay(1000)
            }
        }
    }

    // ---------- pick a .gguf file the user already has ----------
    private fun copyPicked(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val total = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                val tmp = File(modelFile.path + ".copy")
                contentResolver.openInputStream(uri)!!.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 20)
                        var copied = 0L; var last = 0L
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); copied += n
                            if (copied - last > 50L shl 20) { last = copied; emit("pick", "state" to "copying", "done" to copied, "total" to total) }
                        }
                    }
                }
                modelFile.delete(); tmp.renameTo(modelFile)
                emit("pick", "state" to "done", "bytes" to modelFile.length())
            } catch (e: Exception) {
                Log.e("Khadija", "copy failed", e)
                emit("pick", "state" to "failed", "reason" to (e.message ?: ""))
            }
        }
    }

    // ---------- model ----------
    private fun loadModel(systemPrompt: String, key: String) {
        // Same persona and same conversation already loaded (e.g. the page was reopened): keep it.
        if (key == loadedKey && engine.state.value is InferenceEngine.State.ModelReady) {
            emit("model", "state" to "ready"); return
        }
        genJob?.cancel()
        loadJob?.cancel()
        loadJob = lifecycleScope.launch { ensureLocal(systemPrompt, key) }
    }

    /** Loads the model with [systemPrompt]. Returns false (and tells the page) on failure. */
    private suspend fun ensureLocal(systemPrompt: String, key: String): Boolean {
        return try {
            emit("model", "state" to "loading")
            withContext(Dispatchers.Default) {
                // wait for the native library to finish starting and for any running answer to stop
                val s = engine.state.first {
                    it is InferenceEngine.State.Initialized || it is InferenceEngine.State.ModelReady || it is InferenceEngine.State.Error
                }
                loadedKey = null
                if (s is InferenceEngine.State.ModelReady || s is InferenceEngine.State.Error) engine.cleanUp()
                engine.loadModel(modelFile.path)
                emit("model", "state" to "prompt")
                engine.setSystemPrompt(systemPrompt)
            }
            loadedKey = key
            localInSync = true
            emit("model", "state" to "ready")
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Khadija", "load failed", e)
            emit("model", "state" to "failed", "reason" to (e.message ?: e.javaClass.simpleName))
            false
        }
    }

    // ---------- online settings ----------
    private fun onlineProvider() = GeminiProvider(
        endpoint = prefs.getString("onlineEndpoint", "") ?: "",
        appToken = prefs.getString("onlineToken", "") ?: "",
        deviceId = deviceId,
    )

    // ---------- age group (stored only on the phone) ----------
    private fun agePolicy(): AgePolicy {
        val now = System.currentTimeMillis()
        val p = AgePolicy.fromJson(prefs.getString("age", null))
        val settled = p.settle(now)
        if (settled != p) prefs.edit().putString("age", settled.toJson()).apply()
        return settled
    }
    private fun ageGroup(): String? = agePolicy().effective(System.currentTimeMillis())
    /** Online mode and feedback sharing are for adults only. */
    private fun isAdult() = ageGroup() == "adult"

    private fun onlineChosen() = isAdult() && Routing.useOnline(
        enabled = prefs.getBoolean("onlineEnabled", false),
        consent = prefs.getBoolean("onlineConsent", false),
        endpoint = prefs.getString("onlineEndpoint", "") ?: "",
        hasToken = !prefs.getString("onlineToken", "").isNullOrEmpty(),
        quotaExhaustedDay = prefs.getString("quotaDay", null),
        today = today(),
    )

    private data class Payload(val system: String, val key: String, val history: MutableList<Turn>, val names: List<String>)

    private fun parsePayload(payload: String): Payload {
        val p = try { JSONObject(payload) } catch (_: Exception) { JSONObject() }
        val arr = p.optJSONArray("history") ?: JSONArray()
        val history = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { Turn(it.optString("role"), it.optString("content")) }
        }.toMutableList()
        val n = p.optJSONArray("names") ?: JSONArray()
        return Payload(p.optString("system", ""), p.optString("key", ""), history, (0 until n.length()).map { n.optString(it) })
    }

    // ---------- memory ----------
    /** End of a session: ask the current provider for short notes, redact them, merge into encrypted memory. */
    private fun summarize(payload: String) {
        if (!memory.read().enabled) { emit("memory", "state" to "skipped"); return }
        val p = parsePayload(payload)
        if (p.history.size < 4) { emit("memory", "state" to "skipped"); return }
        genJob?.cancel()
        genJob = lifecycleScope.launch {
            emit("memory", "state" to "working")
            try {
                var text: String? = null
                if (onlineChosen()) {
                    text = try {
                        withContext(Dispatchers.IO) { onlineProvider().complete(p.system, p.history + Turn("user", SUMMARY_PROMPT)).text }
                    } catch (e: ProviderException) { null }
                }
                if (text == null) {
                    if (!(modelFile.exists() && modelFile.length() > 100_000_000L)) throw IllegalStateException("no model")
                    if (!localInSync || engine.state.value !is InferenceEngine.State.ModelReady) {
                        if (!ensureLocal(p.system, p.key + ":summary")) throw IllegalStateException("load failed")
                    }
                    val sb = StringBuilder()
                    local.reply(p.system, p.history, SUMMARY_PROMPT).collect { sb.append(it) }
                    text = sb.toString()
                    // The summary request is now in the native history: force a clean reload next time.
                    localInSync = false
                    loadedKey = null
                }
                val notes = MemoryCodec.parseSummary(text ?: "").map { Redactor.redact(it, p.names) }
                val m = memory.read()
                memory.write(m.copy(items = MemoryCodec.merge(m.items, notes), updated = today()))
                emit("memory", "state" to "done", "added" to notes.size)
            } catch (e: kotlinx.coroutines.CancellationException) {
                emit("memory", "state" to "failed", "reason" to "cancelled")
            } catch (e: Exception) {
                Log.w("Khadija", "summary failed", e)
                emit("memory", "state" to "failed", "reason" to (e.message ?: ""))
            }
        }
    }

    // ---------- feedback (opt-in) ----------
    /** {"rating":"down","provider":"local|online","items":[{"role","text"}],"names":[...]} -> redacted -> proxy. */
    private fun sendFeedback(json: String) {
        if (!isAdult() || !prefs.getBoolean("feedbackOptIn", false)) { emit("feedback", "state" to "off"); return }
        val o = try { JSONObject(json) } catch (_: Exception) { emit("feedback", "state" to "failed"); return }
        val namesArr = o.optJSONArray("names") ?: JSONArray()
        val names = (0 until namesArr.length()).map { namesArr.optString(it) }
        val items = o.optJSONArray("items") ?: JSONArray()
        val clean = JSONArray()
        for (i in 0 until minOf(items.length(), 8)) {
            val it = items.optJSONObject(i) ?: continue
            clean.put(JSONObject().put("role", if (it.optString("role") == "assistant") "assistant" else "user")
                .put("text", Redactor.redact(it.optString("text"), names).take(2000)))
        }
        val body = JSONObject().put("rating", if (o.optString("rating") == "up") "up" else "down")
            .put("provider", o.optString("provider", "local")).put("items", clean)
            .put("app_version", packageManager.getPackageInfo(packageName, 0).versionName ?: "")
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { onlineProvider().sendFeedback(body) }
            emit("feedback", "state" to if (ok) "sent" else "failed")
        }
    }

    // ---------- send ----------
    private val safetyTexts by lazy { SafetySession.Texts.load() }

    private val rulesData by lazy { ChatRules.Data.load() }

    /** Per-topic rules (chat_rules.json): their state (grief turns, exercises shown) belongs to one chat. */
    private fun chatRules(chat: String) = ChatRules(rulesData).apply { restore(prefs.getString("rules:$chat", null)) }

    /** The safety state belongs to one chat; it survives the app being closed. */
    private fun safetySession(chat: String) =
        SafetySession(safetyTexts, teen = ageGroup() == "teen").apply { restore(prefs.getString("safety:$chat", null)) }

    /**
     * @param payload JSON from the page: {"system": persona+context, "key": session key, "chat": chat id,
     *                "g": "m"/"f", "history": [{"role","content"}...] ending with this user turn}
     */
    private fun send(text: String, payload: String) {
        val p = try { JSONObject(payload) } catch (_: Exception) { JSONObject() }
        val chat = p.optString("chat", "0")
        val gender = p.optString("g", "m")
        // The page does not offer the chat under 13 or before the age question; this is the backstop.
        when (ageGroup()) {
            null -> { emit("age", "state" to "needed"); return }
            "u13" -> { emit("age", "state" to "u13"); return }
        }
        // Safety first: runs offline on every message, before any provider sees it, in both modes.
        val session = safetySession(chat)
        val decision = session.onUserMessage(text, gender)
        prefs.edit().putString("safety:$chat", session.save()).apply()
        if (decision.kind == SafetySession.Kind.FIXED) {
            // The fixed reply is the whole answer, never followed or mixed with model text.
            Log.i("Khadija", "safety ${decision.reason}")
            emit("safety", "reason" to (decision.reason ?: ""), "text" to (decision.text ?: ""), "crisis" to decision.crisisScreen)
            return
        }
        val inMode = decision.inSafetyMode
        // Then the fixed per-topic rules: some topics get a written answer, others a hidden note.
        val rules = chatRules(chat)
        val rd = rules.onUserMessage(text, gender, inMode)
        prefs.edit().putString("rules:$chat", rules.save()).apply()
        if (rd.fixed) {
            Log.i("Khadija", "topic ${rd.name}")
            emit("safety", "reason" to "TOPIC", "text" to (rd.text ?: ""), "crisis" to false)
            return
        }
        val modelText = text + (decision.note ?: "") + rd.note

        val system = p.optString("system", "")
        val key = p.optString("key", "")
        val arr = p.optJSONArray("history") ?: JSONArray()
        val history = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { Turn(it.optString("role"), it.optString("content")) }
        }.toMutableList()
        if (history.isEmpty() || history.last().role != "user") history.add(Turn("user", text))
        history[history.lastIndex] = Turn("user", modelText)

        val wantOnline = onlineChosen()
        if (!wantOnline && loadJob?.isActive == true) { emit("reply", "state" to "busy"); return }

        genJob = lifecycleScope.launch {
            emit("reply", "state" to "start")
            try {
                if (wantOnline) {
                    val g = onlineProvider()
                    try {
                        emit("route", "provider" to "online")
                        val sb = StringBuilder()
                        // In safety mode nothing is shown until the whole reply has been checked.
                        g.reply(system, history, modelText).guarded().collect { sb.append(it); if (!inMode) emit("reply", "state" to "token", "text" to it) }
                        checkReply(session, rules, sb.toString(), inMode, gender)
                        localInSync = false
                        val src = JSONArray()
                        g.lastSources.take(4).forEach { src.put(JSONObject().put("title", it.title).put("url", it.url)) }
                        emit("reply", "state" to "end", "provider" to "online", "sources" to src.toString(), "remaining" to g.lastRemaining)
                        afterReply(decision, rd)
                        return@launch
                    } catch (e: ProviderException) {
                        Log.w("Khadija", "online failed: ${e.kind} ${e.message}")
                        if (e.kind == ProviderException.Kind.QUOTA) prefs.edit().putString("quotaDay", today()).apply()
                        emit("fallback", "reason" to e.kind.name)
                    }
                }
                // ----- local -----
                if (!(modelFile.exists() && modelFile.length() > 100_000_000L)) {
                    emit("reply", "state" to "failed", "reason" to "no_model"); return@launch
                }
                if (!localInSync || engine.state.value !is InferenceEngine.State.ModelReady) {
                    // Turns answered online are not in the native history: reload with the page's recap.
                    // The recap holds earlier turns; this user turn is sent right after.
                    if (!ensureLocal(system, key + ":sync" + history.size)) {
                        emit("reply", "state" to "failed", "reason" to "load"); return@launch
                    }
                }
                emit("route", "provider" to "local")
                val sb = StringBuilder()
                local.reply(system, history, modelText).collect { piece -> sb.append(piece); if (!inMode) emit("reply", "state" to "token", "text" to piece) }
                checkReply(session, rules, sb.toString(), inMode, gender)
                emit("reply", "state" to "end", "provider" to "local")
                afterReply(decision, rd)
            } catch (e: kotlinx.coroutines.CancellationException) {
                emit("reply", "state" to "stopped")
            } catch (e: Exception) {
                Log.e("Khadija", "generation failed", e)
                emit("reply", "state" to "failed", "reason" to (e.message ?: ""))
            }
        }
    }

    /**
     * The model's reply is checked before it counts; a bad one is replaced with a fixed safe reply.
     * Then non-Egyptian words and clearly wrong-gender forms are fixed, and a reply with more than one
     * question is cut after the first one.
     */
    private fun checkReply(session: SafetySession, rules: ChatRules, reply: String, inMode: Boolean, gender: String) {
        val f = session.filterReply(reply, inMode, gender)
        if (f.replaced) Log.i("Khadija", "reply replaced: ${f.rules}")
        val text = if (f.replaced) f.text else rules.trimQuestions(rules.polish(f.text, gender))
        if (inMode || f.replaced || text != reply) emit("reply", "state" to "replace", "text" to text, "replaced" to f.replaced)
    }

    /** Fixed lines after the reply: the doctor line (chest), "are you safe now?", then an exercise button. */
    private fun afterReply(decision: SafetySession.Decision, rd: ChatRules.Decision) {
        rd.after?.let { emit("followup", "text" to it) }
        decision.followUp?.let { emit("followup", "text" to it) }
        if (rd.exerciseId != null) emit("exercise", "id" to rd.exerciseId, "label" to (rd.exerciseLabel ?: ""))
    }

    inner class Bridge {
        @JavascriptInterface
        fun status(): String {
            val f = modelFile
            return JSONObject()
                .put("model", f.exists() && f.length() > 100_000_000L)
                .put("bytes", if (f.exists()) f.length() else 0L)
                .put("downloading", prefs.getLong("downloadId", -1L) >= 0)
                .put("engine", engine.state.value.javaClass.simpleName)
                .toString()
        }
        @JavascriptInterface fun download(url: String) = runOnUiThread { startDownload(url) }
        @JavascriptInterface fun pick() = runOnUiThread { pickFile.launch(arrayOf("application/octet-stream", "*/*")) }
        @JavascriptInterface fun load(systemPrompt: String, key: String) = runOnUiThread { loadModel(systemPrompt, key) }
        @JavascriptInterface fun send(text: String, payload: String) = runOnUiThread { this@MainActivity.send(text, payload) }
        @JavascriptInterface fun getMemory(): String = MemoryCodec.toJson(memory.read())
        @JavascriptInterface fun setMemoryEnabled(on: Boolean) { val m = memory.read(); memory.write(m.copy(enabled = on)) }
        @JavascriptInterface fun deleteMemoryItem(index: Int) {
            val m = memory.read()
            if (index in m.items.indices) memory.write(m.copy(items = m.items.filterIndexed { i, _ -> i != index }))
        }
        @JavascriptInterface fun clearMemory() { val on = memory.read().enabled; memory.clear(); if (!on) memory.write(memory.read().copy(enabled = false)) }
        @JavascriptInterface fun summarize(payload: String) = runOnUiThread { this@MainActivity.summarize(payload) }
        @JavascriptInterface fun redact(text: String, namesJson: String): String {
            val a = try { JSONArray(namesJson) } catch (_: Exception) { JSONArray() }
            return Redactor.redact(text, (0 until a.length()).map { a.optString(it) })
        }
        /** {"age": effective group or null, "pending": older group waiting a day or null, "teenBanner", "under13"} */
        @JavascriptInterface fun getAge(): String {
            val p = agePolicy()
            val now = System.currentTimeMillis()
            val g = prefs.getString("gender", "m") ?: "m"
            return JSONObject().put("age", p.effective(now) ?: JSONObject.NULL)
                .put("pending", if (p.pending != null && p.effective(now) != p.pending) p.pending else JSONObject.NULL)
                .put("teenBanner", safetyTexts.text("banner", g)).put("under13", safetyTexts.text("under13", g)).toString()
        }
        @JavascriptInterface fun setAge(age: String, gender: String) {
            if (age !in listOf("u13", "teen", "adult")) return
            prefs.edit().putString("age", agePolicy().change(age, System.currentTimeMillis()).toJson())
                .putString("gender", if (gender == "f") "f" else "m").apply()
        }
        @JavascriptInterface fun getFeedbackOptIn(): Boolean = isAdult() && prefs.getBoolean("feedbackOptIn", false)
        @JavascriptInterface fun setFeedbackOptIn(on: Boolean) { prefs.edit().putBoolean("feedbackOptIn", on).apply() }
        @JavascriptInterface fun sendFeedback(json: String) = runOnUiThread { this@MainActivity.sendFeedback(json) }
        @JavascriptInterface fun getOnline(): String = JSONObject()
            .put("enabled", prefs.getBoolean("onlineEnabled", false))
            .put("consent", prefs.getBoolean("onlineConsent", false))
            .put("endpoint", prefs.getString("onlineEndpoint", "") ?: "")
            .put("hasToken", !prefs.getString("onlineToken", "").isNullOrEmpty())
            .put("quotaToday", prefs.getString("quotaDay", null) == today())
            .put("active", onlineChosen())
            .toString()
        /** {"enabled":bool,"consent":bool,"endpoint":"https://...","token":"" (empty keeps the old one)} */
        @JavascriptInterface fun setOnline(json: String) {
            val o = try { JSONObject(json) } catch (_: Exception) { return }
            val e = prefs.edit()
                .putBoolean("onlineEnabled", o.optBoolean("enabled", false))
                .putBoolean("onlineConsent", o.optBoolean("consent", false))
                .putString("onlineEndpoint", o.optString("endpoint", "").trim())
            val t = o.optString("token", "").trim()
            if (t.isNotEmpty()) e.putString("onlineToken", t)
            if (o.optBoolean("clearToken", false)) e.remove("onlineToken")
            e.apply()
        }
        @JavascriptInterface fun emergency(): String =
            try { assets.open("emergency.json").bufferedReader(Charsets.UTF_8).use { it.readText() } } catch (_: Exception) { "{}" }
        @JavascriptInterface fun dial(number: String) = runOnUiThread {
            val clean = number.filter { it.isDigit() || it == '+' }
            if (clean.isNotEmpty()) try { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean"))) } catch (e: Exception) { Log.e("Khadija", "dial failed", e) }
        }
        @JavascriptInterface fun stop() = runOnUiThread { genJob?.cancel() }
        @JavascriptInterface fun deleteModel() = runOnUiThread {
            genJob?.cancel()
            lifecycleScope.launch(Dispatchers.Default) {
                try { if (engine.state.value is InferenceEngine.State.ModelReady) engine.cleanUp() } catch (_: Exception) {}
                modelFile.delete()
                loadedKey = null
                localInSync = true
                emit("model", "state" to "deleted")
            }
        }
    }
}
