package app.skim.reader

/** Builds the prompt for the on-device chat model within its tiny context window. Pure Kotlin so it is unit-testable. */
object ChatPrompt {
  data class Msg(val role: String, val text: String) // role: "user" or "assistant"

  const val PERSONA = "You are Skim, a friendly, practical assistant that runs privately on the user's phone. " +
    "Answer in 1 to 3 short sentences. If you are not sure, say so. Never make up facts, numbers or links."

  const val PROMPT_CHARS = 3000   // ~750 tokens; the rest of the 1280-token window is for the answer
  const val PAGE_CHARS = 900
  const val HISTORY_CHARS = 1500

  /** Character budgets for a model with [ctx] tokens of context; the defaults above are for 1280. */
  private fun scale(ctx: Int) = ctx / 1280.0

  /** The 1-2 pieces of the page that share the most words with the question. */
  fun relevantExcerpt(page: String, question: String, max: Int = PAGE_CHARS, pieces: Int = 2): String {
    if (page.isBlank()) return ""
    val words = question.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 3 }.toSet()
    val chunks = page.chunked(450)
    val scored = chunks.mapIndexed { i, c ->
      val l = c.lowercase(); i to words.count { l.contains(it) }
    }
    val best = scored.filter { it.second > 0 }.sortedByDescending { it.second }.take(pieces).map { it.first }.sorted()
    val picked = if (best.isEmpty()) listOf(0) else best
    return picked.joinToString(" … ") { chunks[it] }.take(max)
  }

  /** Removes chat-template control tokens (<|im_start|>, <|endoftext|>...) so page text or messages can't forge turns. */
  fun sanitize(t: String) = t.replace(Regex("<\\|[^|>\\n]{1,32}\\|>"), "")

  private fun turn(role: String, text: String) = "<|im_start|>$role\n${sanitize(text)}<|im_end|>\n"

  /** [history] ends with the newest user message. Oldest turns are dropped first to fit the budget. */
  fun build(history: List<Msg>, page: String?, ctx: Int = 1280): String {
    val k = scale(ctx)
    val historyChars = (HISTORY_CHARS * k).toInt()
    val question = history.lastOrNull { it.role == "user" }?.text ?: ""
    val excerpt = if (page.isNullOrBlank()) "" else relevantExcerpt(page, question, (PAGE_CHARS * k).toInt(), if (k >= 2) 4 else 2)
    val system = if (excerpt.isEmpty()) PERSONA
      else PERSONA + "\nThe user is asking about a web page they just read. Relevant part of the page:\n\"\"\"\n${sanitize(excerpt)}\n\"\"\"\nUse it to answer; if the answer is not there, say so."
    val kept = ArrayList<Msg>()
    var used = 0
    for (m in history.asReversed()) {
      val cost = m.text.length + 20
      if (kept.isNotEmpty() && used + cost > historyChars) break
      kept.add(0, Msg(m.role, if (m.text.length > historyChars) m.text.take(historyChars) else m.text)); used += cost
    }
    val sb = StringBuilder(turn("system", system))
    for (m in kept) sb.append(turn(m.role, m.text))
    sb.append("<|im_start|>assistant\n")
    return sb.toString()
  }
}
