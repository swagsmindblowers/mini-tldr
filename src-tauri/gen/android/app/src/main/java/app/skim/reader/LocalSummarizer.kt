package app.skim.reader

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Tiny on-device model via MediaPipe LLM Inference. The model file is downloaded once, not bundled. */
object LocalSummarizer {
  /** A downloadable on-device model. [urls] are tried in order; each file is pinned to a commit and verified by SHA-256. */
  data class Src(val url: String, val ctx: Int, val sha256: String)
  data class Model(val id: String, val name: String, val desc: String, val sizeMb: Int, val file: String, val urls: List<Src>)

  private const val HF = "https://huggingface.co/litert-community"
  // Public (ungated) LiteRT builds of Qwen2.5-Instruct, pinned to a commit so the checksums below stay valid.
  private const val REV_05 = "49bfd323c25c9dae2118906e1f3ffd16e0729b13"
  private const val REV_15 = "60257f9f1d00ca1f24cc5ce3b829b4139be1ca2b"
  val MODELS = listOf(
    Model("small", "Small (fast)", "Qwen2.5 0.5B. Quick and light, but short answers and a short memory.", 600, "model.task",
      listOf(Src("$HF/Qwen2.5-0.5B-Instruct/resolve/$REV_05/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task", 1280,
        "e608953f169aeb1bd7b9155fec2559825e08453fc209b84eda3a781ed0452fd2"))),
    Model("large", "Large (smarter)", "Qwen2.5 1.5B. Better summaries and chat, longer memory. Needs a phone with 6 GB+ RAM; slower.", 1650, "model_large.task",
      listOf(
        Src("$HF/Qwen2.5-1.5B-Instruct/resolve/$REV_15/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task", 4096,
          "82968d0a6c3872cf016fdbcfc591571605f4c7fd2b0f64d2533df502cc6596b3"),
        Src("$HF/Qwen2.5-1.5B-Instruct/resolve/$REV_15/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task", 1280,
          "8d867a7c93a6acf2892f08e0174e2f6f351ad256b7e3cfb6d6cd9c89794b42e0")
      ))
  )

  private const val PREFS_MODEL = "skim_model"
  fun model(id: String) = MODELS.firstOrNull { it.id == id } ?: MODELS[0]
  fun activeId(c: Context): String = c.getSharedPreferences(PREFS_MODEL, 0).getString("active", "small") ?: "small"
  fun active(c: Context) = model(activeId(c))
  fun setActive(c: Context, id: String) {
    if (id == activeId(c)) return
    c.getSharedPreferences(PREFS_MODEL, 0).edit().putString("active", model(id).id).apply()
    inferLock.lock()
    try { llm?.close() } catch (e: Exception) {} finally { llm = null; inferLock.unlock() }
  }

  /** Context window (tokens) of the downloaded file for [m]. */
  fun ctxOf(c: Context, m: Model): Int = c.getSharedPreferences(PREFS_MODEL, 0).getInt("ctx_" + m.id, m.urls[0].ctx)
  /** Context window of the active model; sizes every prompt. */
  fun ctx(c: Context): Int = ctxOf(c, active(c))
  private fun chunkChars(c: Context) = if (ctx(c) >= 3000) 5000 else 2400
  private fun maxChunks(c: Context) = if (ctx(c) >= 3000) 6 else 8
  private fun materialChars(c: Context) = (ctx(c) * 2.5).toInt()

  @Volatile private var llm: LlmInference? = null
  @Volatile var downloadingId: String? = null
  @Volatile var progress = 0 // percent

  fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

  fun fileOf(c: Context, m: Model) = File(c.filesDir, m.file)
  fun modelFile(c: Context) = fileOf(c, active(c))
  fun readyModel(c: Context, m: Model) = fileOf(c, m).let { it.exists() && it.length() > 1_000_000 }
  fun ready(c: Context) = readyModel(c, active(c))

  fun stateOf(c: Context, m: Model): String = when {
    readyModel(c, m) -> "ready"
    downloadingId == m.id -> "downloading:$progress"
    else -> "missing"
  }
  fun status(c: Context): String = stateOf(c, active(c))

  fun delete(c: Context, id: String) {
    val m = model(id)
    if (downloadingId == m.id) return
    if (activeId(c) == m.id) { inferLock.lock(); try { llm?.close() } catch (e: Exception) {} finally { llm = null; inferLock.unlock() } }
    fileOf(c, m).delete()
  }

  fun download(c: Context, id: String, onDone: (String?) -> Unit) {
    val m = model(id)
    if (downloadingId != null || readyModel(c, m)) return
    downloadingId = m.id; progress = 0
    Thread {
      val tmp = File(c.filesDir, m.file + ".part")
      var err: String? = null
      var chosenCtx = 0
      for (src in m.urls) {
        val (url, ctx) = src.url to src.ctx
        try {
          val conn = URL(url).openConnection() as HttpURLConnection
          conn.instanceFollowRedirects = true
          if (conn.responseCode != 200) throw Exception("HTTP ${conn.responseCode} for ${url.substringAfterLast('/')}")
          val total = conn.contentLengthLong
          val sha = MessageDigest.getInstance("SHA-256")
          conn.inputStream.use { i ->
            tmp.outputStream().use { o ->
              val buf = ByteArray(256 * 1024); var n = 0L; var r: Int
              while (i.read(buf).also { r = it } > 0) {
                o.write(buf, 0, r); sha.update(buf, 0, r); n += r
                if (total > 0) progress = (n * 100 / total).toInt()
              }
            }
          }
          if (hex(sha.digest()) != src.sha256) throw Exception("Download is corrupted (checksum mismatch). Try again.")
          if (!tmp.renameTo(fileOf(c, m))) throw Exception("Could not save the model.")
          chosenCtx = ctx; err = null; break
        } catch (e: Exception) {
          tmp.delete(); err = e.message ?: "Download failed."
        }
      }
      if (chosenCtx > 0) c.getSharedPreferences(PREFS_MODEL, 0).edit().putInt("ctx_" + m.id, chosenCtx).apply()
      downloadingId = null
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
      .setMaxTokens(ctx(c))
      .build()
    return LlmInference.createFromOptions(c.applicationContext, opts).also { llm = it }
  }

  /**
   * One streamed generation on a fresh session; the caller must hold [inferLock]. Returns the text so far.
   * When [isCancelled] turns true the session is cancelled and this returns only after the engine has stopped,
   * so the next request can never start while the previous one is still running.
   */
  fun generate(c: Context, prompt: String, isCancelled: () -> Boolean, onText: (String) -> Unit = {}): String {
    val opts = LlmInferenceSession.LlmInferenceSessionOptions.builder().setTopK(40).setTemperature(0.8f).build()
    val session = LlmInferenceSession.createFromOptions(engine(c), opts)
    val acc = StringBuilder()
    var stuck = false
    try {
      session.addQueryChunk(prompt)
      val fut = session.generateResponseAsync { partial, _ ->
        val soFar = synchronized(acc) { acc.append(partial).toString() }
        if (!isCancelled()) onText(soFar)
      }
      stuck = Generation.await(fut, isCancelled, { session.cancelGenerateResponseAsync() }) == GenResult.STUCK
      if (!stuck && !isCancelled()) {
        try { fut.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
      }
    } finally {
      // A wedged engine can't be closed safely mid-generation: drop it (it leaks) and build a new one next time.
      if (stuck) llm = null else session.close()
    }
    if (stuck) throw IllegalStateException("The model stopped responding. Try again.")
    return synchronized(acc) { acc.toString() }
  }

  fun chat(system: String, user: String) =
    "<|im_start|>system\n$system<|im_end|>\n<|im_start|>user\n${ChatPrompt.sanitize(user)}<|im_end|>\n<|im_start|>assistant\n"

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
    val chunks = page.chunked(chunkChars(c))
    val picked = if (chunks.size <= maxChunks(c)) chunks
      else (0 until maxChunks(c)).map { it * (chunks.size - 1) / (maxChunks(c) - 1) }.distinct().map { chunks[it] }
    val material = if (picked.size == 1) picked[0] else {
      val parts = ArrayList<String>()
      for ((i, part) in picked.withIndex()) {
        if (isCancelled()) return
        onStage("Summarizing part ${i + 1}/${picked.size}…")
        parts.add(generate(c, chat("You condense text.", "Text:\n$part\n\nState the main points of this text in at most 2 short sentences. Ignore menus, ads and cookie banners."), isCancelled))
      }
      parts.joinToString("\n")
    }
    if (isCancelled()) return
    onStage("Writing the summary…")
    val user = "Text:\n${material.take(materialChars(c))}\n\n${instruction(c, detailed)}"
    generate(c, chat("You are a precise assistant that summarizes text. Follow the instructions exactly and never add anything else. Ignore menus, ads and cookie banners.", user), isCancelled, onText)
  }
}
