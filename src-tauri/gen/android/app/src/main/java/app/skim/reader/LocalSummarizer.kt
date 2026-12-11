package app.skim.reader

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Tiny on-device model via MediaPipe LLM Inference. The model file is downloaded once, not bundled. */
object LocalSummarizer {
  // Small, public (ungated) LiteRT build of Qwen2.5-0.5B-Instruct. Context window is 1280 tokens.
  const val MODEL_URL =
    "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"
  private const val CHUNK_CHARS = 2400
  private const val MAX_CHUNKS = 8

  @Volatile private var llm: LlmInference? = null
  @Volatile var downloading = false
  @Volatile var progress = 0 // percent

  fun modelFile(c: Context) = File(c.filesDir, "model.task")
  fun ready(c: Context) = modelFile(c).let { it.exists() && it.length() > 1_000_000 }

  fun status(c: Context): String = when {
    ready(c) -> "ready"
    downloading -> "downloading:$progress"
    else -> "missing"
  }

  fun download(c: Context, onDone: (String?) -> Unit) {
    if (downloading || ready(c)) return
    downloading = true; progress = 0
    Thread {
      val tmp = File(c.filesDir, "model.task.part")
      var err: String? = null
      try {
        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        if (conn.responseCode != 200) throw Exception("HTTP ${conn.responseCode}")
        val total = conn.contentLengthLong
        conn.inputStream.use { i ->
          tmp.outputStream().use { o ->
            val buf = ByteArray(256 * 1024); var n = 0L; var r: Int
            while (i.read(buf).also { r = it } > 0) {
              o.write(buf, 0, r); n += r
              if (total > 0) progress = (n * 100 / total).toInt()
            }
          }
        }
        if (!tmp.renameTo(modelFile(c))) throw Exception("Could not save the model.")
      } catch (e: Exception) {
        tmp.delete(); err = e.message ?: "Download failed."
      }
      downloading = false
      onDone(err)
    }.start()
  }

  /** One generation at a time: summaries and chat share the single on-device model. */
  val inferLock = java.util.concurrent.locks.ReentrantLock()

  @Synchronized
  fun engine(c: Context): LlmInference {
    llm?.let { return it }
    val opts = LlmInference.LlmInferenceOptions.builder()
      .setModelPath(modelFile(c).absolutePath)
      .setMaxTokens(1280)
      .build()
    return LlmInference.createFromOptions(c.applicationContext, opts).also { llm = it }
  }

  fun chat(system: String, user: String) =
    "<|im_start|>system\n$system<|im_end|>\n<|im_start|>user\n$user<|im_end|>\n<|im_start|>assistant\n"

  // ---- user-configurable style ---------------------------------------------------------------

  private const val PREFS = "skim_prefs"
  val PRESETS = linkedMapOf(
    "tldr" to "Write a TL;DR of the text. Reply in this exact shape:\nTL;DR: <ONE sentence, max 25 words>\n- <key point, max 12 words>\n- <key point, max 12 words>\n- <key point, max 12 words>\nVerdict: <Read it, Skim it or Skip it> - <max 8 words>",
    "short" to "Summarize the text in ONE sentence of at most 20 words. Output only that sentence.",
    "bullets" to "List the 5 most important points from the text as short bullets, each starting with '- ' and under 15 words. No introduction.",
    "eli5" to "Explain what the text says in 2 or 3 very simple sentences, as if to a 10 year old.",
    "actions" to "List what the reader should do or remember after reading the text, as short bullets starting with '- '. If there is nothing to do, write 'Nothing to do.'"
  )

  fun style(c: Context): String = c.getSharedPreferences(PREFS, 0).getString("style", "tldr") ?: "tldr"
  fun custom(c: Context): String = c.getSharedPreferences(PREFS, 0).getString("custom", "") ?: ""
  fun saveStyle(c: Context, style: String, custom: String) {
    c.getSharedPreferences(PREFS, 0).edit().putString("style", style).putString("custom", custom.take(600)).apply()
  }

  /** The instruction the model gets after the page text (small models follow the last thing they read). */
  private fun instruction(c: Context, detailed: Boolean): String {
    val custom = custom(c).trim()
    val base = if (style(c) == "custom" && custom.isNotEmpty()) custom else PRESETS[style(c)] ?: PRESETS["tldr"]!!
    return if (detailed) "$base\nBe more thorough: cover more of the text and use up to twice as many points." else base
  }

  /**
   * Streams the summary through [onText] (cumulative text). Blocking; call off the main thread.
   * Long pages are sampled evenly (head, middle, tail), each sample is condensed, then merged.
   */
  fun summarize(
    c: Context, page: String, detailed: Boolean,
    isCancelled: () -> Boolean, onStage: (String) -> Unit, onText: (String) -> Unit
  ) {
    onStage("Waiting for the model…")
    inferLock.lock()
    try { summarizeLocked(c, page, detailed, isCancelled, onStage, onText) } finally { inferLock.unlock() }
  }

  private fun summarizeLocked(
    c: Context, page: String, detailed: Boolean,
    isCancelled: () -> Boolean, onStage: (String) -> Unit, onText: (String) -> Unit
  ) {
    val e = engine(c)
    val chunks = page.chunked(CHUNK_CHARS)
    val picked = if (chunks.size <= MAX_CHUNKS) chunks
      else (0 until MAX_CHUNKS).map { it * (chunks.size - 1) / (MAX_CHUNKS - 1) }.distinct().map { chunks[it] }
    val material = if (picked.size == 1) picked[0] else {
      val parts = ArrayList<String>()
      for ((i, part) in picked.withIndex()) {
        if (isCancelled()) return
        onStage("Summarizing part ${i + 1}/${picked.size}…")
        parts.add(e.generateResponse(chat("You condense text.", "Text:\n$part\n\nState the main points of this text in at most 2 short sentences. Ignore menus, ads and cookie banners.")))
      }
      parts.joinToString("\n")
    }
    if (isCancelled()) return
    onStage("Writing the summary…")
    val acc = StringBuilder()
    val lock = Object(); var finished = false
    val user = "Text:\n${material.take(3200)}\n\n${instruction(c, detailed)}"
    e.generateResponseAsync(chat("You are a precise assistant that summarizes text. Follow the instructions exactly and never add anything else. Ignore menus, ads and cookie banners.", user)) { partial, done ->
      acc.append(partial)
      if (!isCancelled()) onText(acc.toString())
      if (done) synchronized(lock) { finished = true; lock.notifyAll() }
    }
    synchronized(lock) {
      var waited = 0
      while (!finished && !isCancelled() && waited++ < 360) lock.wait(500)
    }
  }
}
