package app.skim.reader

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Floating Skim bubble drawn over every app. Tapping it reads the visible text of the foreground
 * window and shows an on-device TLDR in a card. Nothing is read until the bubble is tapped.
 */
class SkimAccessibilityService : AccessibilityService() {
  private val ui = Handler(Looper.getMainLooper())
  private lateinit var wm: WindowManager
  private var bubble: TextView? = null
  private var card: View? = null
  private var cardText: TextView? = null
  private var busy = false

  override fun onServiceConnected() {
    wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    addBubble()
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
  override fun onInterrupt() {}
  override fun onDestroy() { bubble?.let { runCatching { wm.removeView(it) } }; dismissCard(); super.onDestroy() }

  private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

  private fun params(w: Int, h: Int) = WindowManager.LayoutParams(
    w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
    PixelFormat.TRANSLUCENT
  ).apply { gravity = Gravity.TOP or Gravity.START }

  private fun addBubble() {
    val size = dp(44)
    val b = TextView(this).apply {
      text = "S"; setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xE6222222.toInt()) }
      alpha = 0.85f
    }
    val lp = params(size, size).apply { x = resources.displayMetrics.widthPixels - size; y = dp(220) }
    var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
    b.setOnTouchListener { _, ev ->
      when (ev.action) {
        MotionEvent.ACTION_DOWN -> { sx = ev.rawX; sy = ev.rawY; ox = lp.x; oy = lp.y; moved = false }
        MotionEvent.ACTION_MOVE -> {
          if (Math.abs(ev.rawX - sx) > dp(6) || Math.abs(ev.rawY - sy) > dp(6)) moved = true
          if (moved) { lp.x = ox + (ev.rawX - sx).toInt(); lp.y = oy + (ev.rawY - sy).toInt(); wm.updateViewLayout(b, lp) }
        }
        MotionEvent.ACTION_UP -> if (!moved) onBubbleTap()
      }
      true
    }
    wm.addView(b, lp); bubble = b
  }

  private fun onBubbleTap() {
    if (busy) return
    showCard("Reading the page…")
    if (!LocalSummarizer.ready(this)) {
      setCard("The on-device model isn't downloaded yet. Open the Skim app and tap “Download model”."); return
    }
    val text = captureScreenText()
    if (text.length < 80) { setCard("Couldn't find readable text on this screen."); return }
    busy = true
    setCard("Summarizing on your device…")
    Thread {
      try {
        LocalSummarizer.summarize(this, text) { t, _ -> ui.post { setCard(t.trim()) } }
      } catch (e: Throwable) {
        ui.post { setCard("Summary failed: ${e.message}") }
      } finally { busy = false }
    }.start()
  }

  // ---- capture -------------------------------------------------------------------------------

  private fun captureScreenText(): String {
    val root = rootInActiveWindow ?: return ""
    val sb = StringBuilder(); var last = ""
    fun walk(n: AccessibilityNodeInfo?, depth: Int) {
      if (n == null || depth > 60 || !n.isVisibleToUser) return
      if (n.packageName == packageName) return
      val id = n.viewIdResourceName ?: ""
      val skip = n.isEditable || id.contains("url_bar") || id.contains("toolbar") || id.contains("omnibox")
      if (!skip) {
        val t = (n.text ?: "").toString().trim()
        if (t.length >= 2 && t != last) { sb.append(t).append('\n'); last = t }
      }
      for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
    }
    walk(root, 0)
    return sb.toString()
  }

  // ---- card ----------------------------------------------------------------------------------

  private fun showCard(initial: String) {
    if (card != null) { setCard(initial); return }
    val tv = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; setPadding(dp(14), dp(8), dp(14), dp(14)); text = initial }
    fun btn(label: String, onClick: () -> Unit) = TextView(this).apply {
      text = label; setTextColor(0xFFBBBBBB.toInt()); textSize = 13f; setPadding(dp(12), dp(10), dp(12), dp(4)); setOnClickListener { onClick() }
    }
    val header = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
      addView(btn("copy") {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Skim", tv.text))
      })
      addView(btn("✕") { dismissCard() })
    }
    val box = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xF2202020.toInt()) }
      addView(header)
      addView(ScrollView(this@SkimAccessibilityService).apply { addView(tv) },
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }
    val m = resources.displayMetrics
    val lp = params(m.widthPixels - dp(24), (m.heightPixels * 0.42).toInt()).apply { x = dp(12); y = dp(48) }
    wm.addView(box, lp); card = box; cardText = tv
  }

  private fun setCard(t: String) { cardText?.text = t }

  private fun dismissCard() { card?.let { runCatching { wm.removeView(it) } }; card = null; cardText = null }
}
