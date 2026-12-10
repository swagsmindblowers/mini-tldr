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

  override fun onWebViewCreate(webView: WebView) {
    web = webView
    webView.addJavascriptInterface(Bridge(), "SkimShare")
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
