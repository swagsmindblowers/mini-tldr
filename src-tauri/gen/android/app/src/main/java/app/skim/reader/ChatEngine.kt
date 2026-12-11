package app.skim.reader

import android.content.Context

/** Chat with the on-device model: assistant commands first, the language model for everything else. */
object ChatEngine {
  @Volatile private var stopped = false

  fun stop() { stopped = true }

  /**
   * Handles one user message. [emit] gets ("reply", fullText) for instant answers, or
   * ("delta", textSoFar) while the model streams, then ("done", fullText). Blocking.
   */
  fun send(c: Context, text: String, emit: (String, String) -> Unit) {
    val history = ChatStore.load(c)
    history.add(ChatPrompt.Msg("user", text))
    stopped = false

    val action = Router.parse(text)
    if (action != null) {
      val reply = try { ActionRunner.run(c, action) } catch (e: Exception) { "That didn't work: ${e.message}" }
      history.add(ChatPrompt.Msg("assistant", reply)); ChatStore.save(c, history)
      emit("reply", reply); return
    }

    if (!LocalSummarizer.ready(c)) {
      val m = "I need the on-device model first. Go to Home and download a model. Commands like timers, notes and reminders work without it."
      history.add(ChatPrompt.Msg("assistant", m)); ChatStore.save(c, history)
      emit("reply", m); return
    }

    val prompt = ChatPrompt.build(history, PageStore.text.ifBlank { null }, LocalSummarizer.ctx(c))
    val acc = StringBuilder()
    emit("delta", "")
    try {
      LocalSummarizer.inferLock.lock()
      try {
        val e = LocalSummarizer.engine(c)
        val lock = Object(); var finished = false
        e.generateResponseAsync(prompt) { partial, done ->
          acc.append(partial)
          if (!stopped) emit("delta", acc.toString())
          if (done) synchronized(lock) { finished = true; lock.notifyAll() }
        }
        synchronized(lock) { var waited = 0; while (!finished && waited++ < 240) lock.wait(500) }
      } finally { LocalSummarizer.inferLock.unlock() }
    } catch (e: Throwable) {
      val m = "Sorry, the model hit a problem: ${e.message ?: e.javaClass.simpleName}"
      acc.setLength(0); acc.append(m)
    }
    val answer = acc.toString().trim().ifEmpty { "(no answer)" }
    history.add(ChatPrompt.Msg("assistant", answer)); ChatStore.save(c, history)
    emit("done", answer)
  }
}
