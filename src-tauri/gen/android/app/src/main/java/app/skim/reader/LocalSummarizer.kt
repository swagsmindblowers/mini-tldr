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

  @Synchronized
  private fun engine(c: Context): LlmInference {
    llm?.let { return it }
    val opts = LlmInference.LlmInferenceOptions.builder()
      .setModelPath(modelFile(c).absolutePath)
      .setMaxTokens(1280)
      .build()
    return LlmInference.createFromOptions(c.applicationContext, opts).also { llm = it }
  }

  private fun chat(system: String, user: String) =
    "<|im_start|>system\n$system<|im_end|>\n<|im_start|>user\n$user<|im_end|>\n<|im_start|>assistant\n"

  private fun finalSys(detailed: Boolean) =
    "You write concise TL;DRs. Format exactly: first line 'TL;DR: <one sentence>', then " +
      (if (detailed) "5 to 8 short bullet lines" else "up to 4 short bullet lines") +
      " starting with '- ', then a last line 'Verdict: Read it | Skim it | Skip it - <short reason>'. Ignore menus, ads and cookie banners."

  /**
   * Streams the summary through [onText] (cumulative text). Blocking; call off the main thread.
   * Long pages are sampled evenly (head, middle, tail), each sample is condensed, then merged.
   */
  fun summarize(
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
        parts.add(e.generateResponse(chat("Summarize the key points in at most 3 short sentences. Ignore menus and ads.", part)))
      }
      parts.joinToString("\n")
    }
    if (isCancelled()) return
    onStage("Writing the summary…")
    val acc = StringBuilder()
    val lock = Object(); var finished = false
    e.generateResponseAsync(chat(finalSys(detailed), material)) { partial, done ->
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
