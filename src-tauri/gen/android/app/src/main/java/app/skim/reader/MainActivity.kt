package app.skim.reader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.io.File

/** Receives Share -> Skim (text, URL, PDF, image, docx, html) and hands it to the web UI. */
class MainActivity : TauriActivity() {
  private var pending: String? = null
  private var web: WebView? = null

  // Polled by the UI so a share that arrives before the page has loaded is not lost.
  inner class Bridge {
    @JavascriptInterface
    @Synchronized
    fun take(): String? = pending.also { pending = null }
  }

  // Setup for the floating-bubble mode: accessibility permission + on-device model.
  inner class Setup {
    @JavascriptInterface fun model(): String = LocalSummarizer.status(this@MainActivity)
    @JavascriptInterface fun service(): Boolean {
      val on = android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
      return on.contains("$packageName/")
    }
    @JavascriptInterface fun getStyle(): String = JSONObject()
      .put("style", LocalSummarizer.style(this@MainActivity)).put("custom", LocalSummarizer.custom(this@MainActivity))
      .put("presets", JSONObject(LocalSummarizer.PRESETS as Map<*, *>)).toString()
    @JavascriptInterface fun saveStyle(style: String, custom: String) = LocalSummarizer.saveStyle(this@MainActivity, style, custom)
    @JavascriptInterface fun openAccessibility() {
      startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    @JavascriptInterface fun models(): String {
      val a = org.json.JSONArray(); val act = LocalSummarizer.activeId(this@MainActivity)
      LocalSummarizer.MODELS.forEach { m ->
        a.put(JSONObject().put("id", m.id).put("name", m.name).put("desc", m.desc).put("mb", m.sizeMb)
          .put("state", LocalSummarizer.stateOf(this@MainActivity, m)).put("active", m.id == act))
      }
      return a.toString()
    }
    @JavascriptInterface fun setModel(id: String) = LocalSummarizer.setActive(this@MainActivity, id)
    @JavascriptInterface fun deleteModel(id: String) = LocalSummarizer.delete(this@MainActivity, id)
    @JavascriptInterface fun downloadModel(id: String) {
      LocalSummarizer.download(this@MainActivity, id) { err ->
        web?.post { web?.evaluateJavascript("window.__skimSetup&&window.__skimSetup(${JSONObject.quote(err ?: "")})", null) }
      }
    }
  }

  // Chat + assistant, shared with the web UI.
  inner class Chat {
    private fun js(type: String, text: String) {
      web?.post { web?.evaluateJavascript("window.__skimChat&&window.__skimChat(${JSONObject.quote(type)},${JSONObject.quote(text)})", null) }
    }
    @JavascriptInterface fun send(text: String) {
      if (text.isBlank()) return
      Thread { try { ChatEngine.send(this@MainActivity, text.trim()) { t, m -> js(t, m) } } catch (e: Throwable) { js("reply", "Something went wrong: ${e.message}") } }.start()
    }
    @JavascriptInterface fun stop() = ChatEngine.stop()
    @JavascriptInterface fun history(): String {
      val a = org.json.JSONArray()
      ChatStore.load(this@MainActivity).forEach { a.put(JSONObject().put("role", it.role).put("text", it.text)) }
      return a.toString()
    }
    @JavascriptInterface fun newChat() { ChatStore.clear(this@MainActivity) }
    @JavascriptInterface fun page(): String =
      if (PageStore.text.isBlank()) "" else JSONObject().put("label", PageStore.label).put("chars", PageStore.text.length).toString()
    @JavascriptInterface fun detachPage() = PageStore.clear()
    @JavascriptInterface fun takeOpen(): Boolean { val o = PageStore.openChat; PageStore.openChat = false; return o }
    @JavascriptInterface fun notes(): String {
      val a = org.json.JSONArray(); NoteStore.all(this@MainActivity).forEach { a.put(it) }; return a.toString()
    }
    @JavascriptInterface fun deleteNote(i: Int) { NoteStore.delete(this@MainActivity, i) }
    @JavascriptInterface fun addNote(t: String) { if (t.isNotBlank()) NoteStore.add(this@MainActivity, t.trim()) }
    @JavascriptInterface fun reminders(): String {
      val a = org.json.JSONArray()
      ReminderStore.upcoming(this@MainActivity).forEach { a.put(JSONObject().put("at", it.at).put("text", it.text)) }
      return a.toString()
    }
    @JavascriptInterface fun askNotifications() {
      if (android.os.Build.VERSION.SDK_INT >= 33 &&
          checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
        runOnUiThread { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7) }
    }
  }

  override fun onWebViewCreate(webView: WebView) {
    web = webView
    webView.addJavascriptInterface(Chat(), "SkimChat")
    webView.addJavascriptInterface(Bridge(), "SkimShare")
    webView.addJavascriptInterface(Setup(), "SkimSetup")
  }

  override fun onResume() {
    super.onResume()
    SkimAccessibilityService.instance?.showBubble()
    if (PageStore.openChat) web?.post { web?.evaluateJavascript("window.__skimOpenChat&&window.__skimOpenChat()", null) }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    stash(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    stash(intent)
  }

  private fun stash(intent: Intent?) {
    if (intent?.action != Intent.ACTION_SEND) return
    val uri: Uri? = intent.getParcelableExtra(Intent.EXTRA_STREAM)
    val text = intent.getStringExtra(Intent.EXTRA_TEXT)
    val type = intent.type ?: ""
    Thread {
      val json = JSONObject()
      try {
        if (uri != null) json.put("path", copyToCache(uri, type))
        else if (!text.isNullOrBlank()) json.put("text", text)
        else return@Thread
      } catch (e: Exception) {
        json.put("error", e.message ?: "Could not read the shared item.")
      }
      synchronized(this) { pending = json.toString() }
      web?.post { web?.evaluateJavascript("window.__skimCheck&&window.__skimCheck()", null) }
    }.start()
  }

  private fun copyToCache(uri: Uri, type: String): String {
    cacheDir.listFiles { f -> f.name.startsWith("share_") }?.forEach { it.delete() }
    val ext = when {
      type == "application/pdf" -> "pdf"
      type == "image/png" -> "png"
      type.startsWith("image/") -> "jpg"
      type.endsWith("wordprocessingml.document") -> "docx"
      type == "text/html" -> "html"
      else -> "txt"
    }
    val out = File(cacheDir, "share_${System.currentTimeMillis()}.$ext")
    val max = 30L * 1024 * 1024 // API request limit is 32 MB
    contentResolver.openInputStream(uri)!!.use { i ->
      out.outputStream().use { o ->
        val buf = ByteArray(64 * 1024); var n = 0L; var r: Int
        while (i.read(buf).also { r = it } > 0) {
          n += r
          if (n > max) { out.delete(); throw Exception("File is larger than 30 MB.") }
          o.write(buf, 0, r)
        }
      }
    }
    return out.absolutePath
  }
}
