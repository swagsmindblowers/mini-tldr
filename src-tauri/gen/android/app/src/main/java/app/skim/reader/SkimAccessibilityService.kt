package app.skim.reader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Floating Skim bubble drawn over every app. Tapping it scrolls the page you are viewing, reads its
 * text and shows an on-device TLDR in a bottom card. Nothing is read until the bubble is tapped.
 */
class SkimAccessibilityService : AccessibilityService() {
  companion object {
    @Volatile var instance: SkimAccessibilityService? = null
    private const val MAX_PASSES = 80
    private const val MAX_CHARS = 40_000
    private const val MAX_READ_MS = 60_000L
  }

  private val ui = Handler(Looper.getMainLooper())
  private lateinit var wm: WindowManager
  private var bubble: TextView? = null
  private var card: Card? = null
  @Volatile private var busy = false
  @Volatile private var cancelled = false
  @Volatile private var reading = false
  @Volatile private var stopReading = false
  private var lastPage = ""
  private var lastApp = ""
  private var lastText = ""

  override fun onServiceConnected() {
    instance = this
    wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    showBubble()
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
  override fun onInterrupt() {}
  override fun onDestroy() {
    instance = null; cancelled = true
    removeBubble(); card?.let { runCatching { wm.removeView(it.root) } }; card = null
    super.onDestroy()
  }

  private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

  private fun params(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
    w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT
  ).apply { gravity = Gravity.TOP or Gravity.START }

  // ---- palette -------------------------------------------------------------------------------

  private class Pal(val bg: Int, val text: Int, val sub: Int, val line: Int, val chip: Int)

  private fun pal(): Pal {
    val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    return if (night) Pal(0xFF1E1F22.toInt(), 0xFFEDEDED.toInt(), 0xFF9AA0A6.toInt(), 0xFF3A3B3F.toInt(), 0xFF2B2C30.toInt())
    else Pal(0xFFFFFFFF.toInt(), 0xFF1B1B1F.toInt(), 0xFF6B6F76.toInt(), 0xFFE3E5E8.toInt(), 0xFFF2F3F5.toInt())
  }

  // ---- bubble --------------------------------------------------------------------------------

  fun showBubble() {
    if (bubble != null) return
    val size = dp(40)
    val sw = resources.displayMetrics.widthPixels
    val b = TextView(this).apply {
      text = "S"; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
      typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; alpha = 0.7f
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xF0111111.toInt()); setStroke(dp(1), 0x55FFFFFF) }
    }
    val lp = params(size, size, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE).apply { x = sw - size; y = dp(220) }
    var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
    val hide = Runnable {
      removeBubble()
      Toast.makeText(this, "Skim hidden. Open the Skim app to bring it back.", Toast.LENGTH_LONG).show()
    }
    b.setOnTouchListener { _, ev ->
      when (ev.action) {
        MotionEvent.ACTION_DOWN -> { sx = ev.rawX; sy = ev.rawY; ox = lp.x; oy = lp.y; moved = false; b.alpha = 1f; ui.postDelayed(hide, 800) }
        MotionEvent.ACTION_MOVE -> {
          if (Math.abs(ev.rawX - sx) > dp(6) || Math.abs(ev.rawY - sy) > dp(6)) { moved = true; ui.removeCallbacks(hide) }
          if (moved) { lp.x = ox + (ev.rawX - sx).toInt(); lp.y = oy + (ev.rawY - sy).toInt(); runCatching { wm.updateViewLayout(b, lp) } }
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          ui.removeCallbacks(hide); b.alpha = 0.7f
          if (moved) snap(b, lp, size)
          else if (ev.action == MotionEvent.ACTION_UP) { b.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onBubbleTap() }
        }
      }
      true
    }
    wm.addView(b, lp); bubble = b
  }

  private fun snap(b: View, lp: WindowManager.LayoutParams, size: Int) {
    val sw = resources.displayMetrics.widthPixels
    val target = if (lp.x + size / 2 < sw / 2) 0 else sw - size
    ValueAnimator.ofInt(lp.x, target).apply {
      duration = 180
      addUpdateListener { lp.x = it.animatedValue as Int; runCatching { wm.updateViewLayout(b, lp) } }
      start()
    }
  }

  private fun removeBubble() { bubble?.let { runCatching { wm.removeView(it) } }; bubble = null }

  // ---- flow ----------------------------------------------------------------------------------

  private fun onBubbleTap() {
    if (busy) { if (reading) { stopReading = true; card?.status("Wrapping up…", true) }; return }
    startRun(detailed = false, reuse = false)
  }

  private fun startRun(detailed: Boolean, reuse: Boolean) {
    if (busy) return
    val cd = ensureCard()
    cd.reset()
    if (!LocalSummarizer.ready(this)) {
      cd.status("The on-device model isn't downloaded yet. Open Skim and tap “Download model”.", false); return
    }
    busy = true; cancelled = false; stopReading = false
    Thread {
      try {
        val page = if (reuse && lastPage.isNotEmpty()) lastPage else {
          reading = true
          ui.post { card?.status("Reading page…", true, true) }
          readFullPage { n -> ui.post { if (stopReading) card?.status("Wrapping up…", true) else card?.status("Reading page… $n screens", true, true) } }.also { reading = false }
        }
        if (cancelled) return@Thread
        if (page.length < 80) { ui.post { card?.status("Couldn't find readable text on this screen.", false) }; return@Thread }
        lastPage = page
        PageStore.set(lastApp, page)
        ui.post { card?.subtitle("$lastApp · $readNote · ${page.length / 1000 + 1}k characters") }
        LocalSummarizer.summarize(this, page, detailed, { cancelled },
          { stage -> ui.post { if (card?.hasText == false) card?.status(stage, true) } },
          { text -> ui.post { lastText = text.trim(); card?.render(SummaryFormatter.parse(lastText), text) } })
        if (!cancelled) ui.post { card?.done() }
      } catch (e: Throwable) {
        ui.post { card?.status("Summary failed: ${e.message ?: e.javaClass.simpleName}", false) }
      } finally { reading = false; busy = false }
    }.start()
  }

  // ---- reading the whole page ----------------------------------------------------------------

  @Volatile private var readNote = ""

  /** A fingerprint of what is on screen, used to tell whether a scroll actually moved the page. */
  private fun signature(): Int = visibleLines(false).hashCode()

  /** Scrolls until the page stops moving, collecting text from every screen. */
  private fun readFullPage(progress: (Int) -> Unit): String {
    val acc = PageAccumulator()
    val start = SystemClock.uptimeMillis()
    lastApp = appLabel(rootInActiveWindow?.packageName?.toString())
    // Many browsers expose the whole document in the accessibility tree, even the parts off screen.
    acc.add(visibleLines(true))
    val treeChars = acc.chars
    var screens = 1; var stalls = 0; var swipeMode = false; var moves = 0; var swipeMoves = 0
    var sig = signature()
    while (!cancelled && !stopReading && screens < MAX_PASSES && acc.chars < MAX_CHARS && SystemClock.uptimeMillis() - start < MAX_READ_MS) {
      val acted = if (swipeMode) swipe(true) else scrollOnce(true)
      // wait for the page to settle after the scroll (smooth scrolling + lazy loading)
      var newSig = sig; var waited = 0
      while (waited < 1200) {
        Thread.sleep(250); waited += 250
        val cur = signature()
        if (cur != sig && cur == newSig) break // changed and stable
        newSig = cur
      }
      acc.add(visibleLines(true))
      if (acted && newSig != sig) {
        sig = newSig; stalls = 0; screens++; moves++; if (swipeMode) swipeMoves++
        progress(screens)
      } else if (!swipeMode && moves == 0 && swipeTarget() != null) {
        swipeMode = true // the scroll action did nothing: try real swipes, but only inside a scrollable area
      } else if (++stalls >= 2) break // reached the end
    }
    // put the user back where they were
    for (i in 0 until moves) {
      val ok = if (i < swipeMoves) swipe(false) else scrollOnce(false)
      if (!ok) break
      Thread.sleep(120)
    }
    readNote = "$screens screens" + (if (stopReading) " · stopped early" else "") + (if (treeChars > 0 && moves == 0) " · couldn't scroll this page" else "")
    return acc.text()
  }

  private fun appLabel(pkg: String?): String = try {
    if (pkg == null) "This page" else packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
  } catch (e: Exception) { "This page" }

  private fun scrollOnce(forward: Boolean): Boolean {
    val root = rootInActiveWindow ?: return false
    val s = findScroller(root) ?: return false
    return s.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
  }

  /** Largest visible scrollable node (the page body, not a tab strip). */
  private fun findScroller(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var best: AccessibilityNodeInfo? = null; var bestArea = 0L
    val r = Rect()
    fun walk(n: AccessibilityNodeInfo?, depth: Int) {
      if (n == null || depth > 60 || !n.isVisibleToUser) return
      if (n.isScrollable && n.className?.toString()?.contains("Horizontal") != true) {
        n.getBoundsInScreen(r)
        val area = r.width().toLong() * r.height()
        if (area > bestArea) { bestArea = area; best = n }
      }
      for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
    }
    walk(root, 0)
    return best
  }

  /** Bounds of a big scrollable area, or null. Swipes stay inside it so they can't hit buttons or other apps' gestures. */
  private fun swipeTarget(): Rect? {
    val node = rootInActiveWindow?.let { findScroller(it) } ?: return null
    val r = Rect(); node.getBoundsInScreen(r)
    val m = resources.displayMetrics
    return if (r.height() >= m.heightPixels * 0.25 && r.width() >= m.widthPixels * 0.5) r else null
  }

  private fun swipe(forward: Boolean): Boolean {
    val b = swipeTarget() ?: return false
    val x = b.exactCenterX()
    val y1 = b.top + b.height() * (if (forward) 0.70f else 0.30f)
    val y2 = b.top + b.height() * (if (forward) 0.30f else 0.70f)
    val path = Path().apply { moveTo(x, y1); lineTo(x, y2) }
    val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 500)).build()
    val latch = CountDownLatch(1); var ok = false
    val cb = object : GestureResultCallback() {
      override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
      override fun onCancelled(d: GestureDescription?) { latch.countDown() }
    }
    ui.post { dispatchGesture(g, cb, null) }
    latch.await(2, TimeUnit.SECONDS)
    return ok
  }

  private fun visibleLines(includeOffscreen: Boolean): List<String> {
    val root = rootInActiveWindow ?: return emptyList()
    val out = ArrayList<String>()
    fun walk(n: AccessibilityNodeInfo?, depth: Int) {
      if (n == null || depth > 80) return
      if (n.packageName?.toString() == packageName) return
      val shown = n.isVisibleToUser
      if (shown || includeOffscreen) {
        val id = n.viewIdResourceName ?: ""
        val skip = n.isEditable || id.contains("url_bar") || id.contains("toolbar") || id.contains("omnibox")
        if (!skip) {
          var t = (n.text ?: "").toString().trim()
          if (t.isEmpty() && n.childCount == 0) t = (n.contentDescription ?: "").toString().trim()
          if (t.length >= 2) out.add(t)
        }
      }
      for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
    }
    walk(root, 0)
    return out
  }

  // ---- card ----------------------------------------------------------------------------------

  private class MaxHeightScroll(c: Context, val maxH: Int) : ScrollView(c) {
    override fun onMeasure(w: Int, h: Int) {
      super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
    }
  }

  private fun ensureCard(): Card {
    card?.let { return it }
    val c = Card(pal())
    wm.addView(c.root, c.lp)
    c.root.alpha = 0f; c.root.translationY = dp(40).toFloat()
    c.root.animate().alpha(1f).translationY(0f).setDuration(180).start()
    card = c
    return c
  }

  private fun openChat() {
    PageStore.openChat = true
    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    dismissCard()
  }

  private fun dismissCard() {
    cancelled = true
    val c = card ?: return
    card = null
    c.root.animate().alpha(0f).translationY(dp(40).toFloat()).setDuration(160)
      .withEndAction { runCatching { wm.removeView(c.root) } }.start()
  }

  private fun textBtn(label: String, color: Int, weight: Float = 0f, onClick: () -> Unit) = TextView(this).apply {
    text = label; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
    gravity = Gravity.CENTER; setPadding(dp(10), dp(10), dp(10), dp(10)); setOnClickListener { onClick() }
    layoutParams = LinearLayout.LayoutParams(if (weight > 0) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
  }

  private inner class Card(val p: Pal) {
    private val c: Context = this@SkimAccessibilityService
    val root = LinearLayout(c)
    private val sub = TextView(c)
    private val statusRow = LinearLayout(c)
    private val statusText = TextView(c)
    private val label = TextView(c)
    private val tldr = TextView(c)
    private val bullets = TextView(c)
    private val chip = TextView(c)
    private val actions = LinearLayout(c)
    val lp: WindowManager.LayoutParams
    var hasText = false
    private var onSkip: () -> Unit = { dismissCard() }

    init {
      val r = dp(20).toFloat()
      root.orientation = LinearLayout.VERTICAL
      root.background = GradientDrawable().apply {
        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f); setColor(p.bg); setStroke(dp(1), p.line)
      }
      root.setPadding(dp(20), dp(8), dp(20), dp(20))

      // header: drag handle + app/progress subtitle + close; swipe down on it to dismiss
      val header = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
      header.addView(View(c).apply {
        background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(p.line) }
      }, LinearLayout.LayoutParams(dp(36), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) })
      val titleRow = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
      sub.setTextColor(p.sub); sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); sub.text = "Skim"
      titleRow.addView(sub, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
      titleRow.addView(textBtn("✕", p.sub) { dismissCard() })
      header.addView(titleRow)
      var downY = 0f
      header.setOnTouchListener { _, ev ->
        when (ev.action) {
          MotionEvent.ACTION_DOWN -> downY = ev.rawY
          MotionEvent.ACTION_MOVE -> root.translationY = Math.max(0f, ev.rawY - downY)
          MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
            if (ev.rawY - downY > dp(70)) dismissCard() else root.animate().translationY(0f).setDuration(120).start()
        }
        true
      }
      root.addView(header)

      // status row (spinner + stage + stop)
      statusRow.orientation = LinearLayout.HORIZONTAL; statusRow.gravity = Gravity.CENTER_VERTICAL
      statusRow.addView(ProgressBar(c, null, android.R.attr.progressBarStyleSmall), LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(10) })
      statusText.setTextColor(p.text); statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      statusRow.addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
      statusRow.addView(textBtn("Stop", p.sub) { onSkip() })
      root.addView(statusRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

      // result content
      val content = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
      label.text = "TL;DR"; label.setTextColor(p.sub); label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); label.letterSpacing = 0.1f
      tldr.setTextColor(p.text); tldr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); tldr.typeface = Typeface.DEFAULT_BOLD
      bullets.setTextColor(p.text); bullets.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); bullets.setLineSpacing(dp(3).toFloat(), 1f)
      chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); chip.setPadding(dp(12), dp(6), dp(12), dp(6))
      content.addView(label)
      content.addView(tldr, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
      content.addView(bullets, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
      content.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
      val maxH = (resources.displayMetrics.heightPixels * 0.5).toInt()
      root.addView(MaxHeightScroll(c, maxH).apply { addView(content) },
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

      // actions
      actions.orientation = LinearLayout.HORIZONTAL
      actions.addView(textBtn("Ask", p.text, 1f) { openChat() })
      actions.addView(textBtn("Copy", p.text, 1f) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Skim", lastText))
        Toast.makeText(c, "Copied", Toast.LENGTH_SHORT).show()
      })
      actions.addView(textBtn("Share", p.text, 1f) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, lastText), "Share summary")
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      })
      actions.addView(textBtn("Longer", p.text, 1f) { startRun(detailed = true, reuse = true) })
      actions.addView(textBtn("Redo", p.text, 1f) { startRun(detailed = false, reuse = false) })
      root.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

      // tap outside to dismiss (but not while we are scrolling the page underneath)
      root.setOnTouchListener { _, ev ->
        if (ev.action == MotionEvent.ACTION_OUTSIDE && !reading) { dismissCard(); true } else false
      }

      lp = WindowManager.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        PixelFormat.TRANSLUCENT
      ).apply { gravity = Gravity.BOTTOM }
      reset()
    }

    fun reset() {
      hasText = false; lastText = ""
      label.visibility = View.GONE; tldr.visibility = View.GONE; bullets.visibility = View.GONE
      chip.visibility = View.GONE; actions.visibility = View.GONE
      status("Starting…", true)
    }

    fun subtitle(s: String) { sub.text = s }

    fun status(msg: String, spinning: Boolean, readingPage: Boolean = false) {
      statusRow.visibility = View.VISIBLE
      statusRow.getChildAt(0).visibility = if (spinning) View.VISIBLE else View.GONE
      val btn = statusRow.getChildAt(2) as TextView
      btn.visibility = if (spinning) View.VISIBLE else View.GONE
      if (readingPage) { btn.text = "Summarize now"; onSkip = { stopReading = true; status("Wrapping up…", true) } }
      else { btn.text = "Stop"; onSkip = { dismissCard() } }
      statusText.text = msg
    }

    fun render(pr: SummaryFormatter.Parsed, raw: String) {
      hasText = true
      statusRow.visibility = View.GONE
      label.visibility = View.VISIBLE
      label.text = if (LocalSummarizer.style(c) == "tldr") "TL;DR" else "SUMMARY"
      tldr.visibility = View.VISIBLE; tldr.text = if (pr.tldr.isEmpty()) raw.trim() else pr.tldr
      bullets.visibility = if (pr.bullets.isEmpty()) View.GONE else View.VISIBLE
      bullets.text = pr.bullets.joinToString("\n") { "•  $it" }
      if (pr.verdict != null) {
        val col = when (pr.verdict) { "Read it" -> 0xFF2E7D32.toInt(); "Skim it" -> 0xFFB26A00.toInt(); else -> 0xFFC62828.toInt() }
        chip.visibility = View.VISIBLE
        chip.text = if (pr.reason != null) "${pr.verdict} · ${pr.reason}" else pr.verdict
        chip.setTextColor(col)
        chip.background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor((col and 0x00FFFFFF) or 0x22000000) }
      } else chip.visibility = View.GONE
    }

    fun done() { actions.visibility = View.VISIBLE }
  }
}
