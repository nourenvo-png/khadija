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
import com.khadija.app.safety.SafetyDetector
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
        /** Appended (hidden from the user) to a CONCERN message before it reaches the model. */
        const val SAFETY_NOTE = "\n\n(ملاحظة لخديجة مش من المستخدم: الكلام ده ممكن يكون علامة ضيق شديد. خديجة اتطمنت عليه بالفعل. كمّلي بهدوء ودفء، اسمعي، واسألي سؤال واحد. متديش أرقام تليفونات.)"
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

    private fun onlineChosen() = Routing.useOnline(
        enabled = prefs.getBoolean("onlineEnabled", false),
        consent = prefs.getBoolean("onlineConsent", false),
        endpoint = prefs.getString("onlineEndpoint", "") ?: "",
        hasToken = !prefs.getString("onlineToken", "").isNullOrEmpty(),
        quotaExhaustedDay = prefs.getString("quotaDay", null),
        today = today(),
    )

    // ---------- send ----------
    /**
     * @param payload JSON from the page: {"system": persona+context, "key": session key,
     *                "history": [{"role","content"}...] ending with this user turn}
     */
    private fun send(text: String, payload: String) {
        // Safety first: runs offline on every message, before any provider sees it, in both modes.
        val risk = SafetyDetector.assess(text)
        if (risk.isRisk) {
            Log.i("Khadija", "safety ${risk.level} ${risk.matched}")
            val cont = risk.level == SafetyDetector.Level.CONCERN
            emit("safety", "level" to risk.level.name, "matched" to risk.matched.joinToString(","), "continue" to cont)
            // HIGH: the fixed reply is the whole answer; no model ever sees the message.
            if (!cont) return
        }
        // CONCERN: after the fixed reply, the model continues, told to check on the person gently.
        val modelText = if (risk.level == SafetyDetector.Level.CONCERN) text + SAFETY_NOTE else text

        val p = try { JSONObject(payload) } catch (_: Exception) { JSONObject() }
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
                        g.reply(system, history, modelText).collect { sb.append(it); emit("reply", "state" to "token", "text" to it) }
                        localInSync = false
                        val src = JSONArray()
                        g.lastSources.take(4).forEach { src.put(JSONObject().put("title", it.title).put("url", it.url)) }
                        emit("reply", "state" to "end", "provider" to "online", "sources" to src.toString(), "remaining" to g.lastRemaining)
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
                local.reply(system, history, modelText).collect { piece -> emit("reply", "state" to "token", "text" to piece) }
                emit("reply", "state" to "end", "provider" to "local")
            } catch (e: kotlinx.coroutines.CancellationException) {
                emit("reply", "state" to "stopped")
            } catch (e: Exception) {
                Log.e("Khadija", "generation failed", e)
                emit("reply", "state" to "failed", "reason" to (e.message ?: ""))
            }
        }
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
