package app.skim.reader

import java.util.concurrent.Future

enum class GenResult { FINISHED, CANCELLED, STUCK }

/** Waits for an on-device generation to really end, so the engine is never started twice at once. */
object Generation {
  /**
   * Blocks until [future] is done. Calls [cancel] once [isCancelled] turns true or [timeoutMs] passes, then
   * waits up to [graceMs] for the engine to stop. STUCK means it never did: the caller must not reuse the engine.
   */
  fun await(
    future: Future<*>, isCancelled: () -> Boolean, cancel: () -> Unit,
    timeoutMs: Long = 180_000, graceMs: Long = 10_000,
    now: () -> Long = System::currentTimeMillis, sleep: (Long) -> Unit = Thread::sleep
  ): GenResult {
    val start = now(); var cancelAt = -1L
    while (!future.isDone) {
      val t = now()
      if (cancelAt < 0 && (isCancelled() || t - start > timeoutMs)) { cancelAt = t; cancel() }
      if (cancelAt >= 0 && t - cancelAt > graceMs) return GenResult.STUCK
      sleep(50)
    }
    return if (cancelAt >= 0) GenResult.CANCELLED else GenResult.FINISHED
  }
}
