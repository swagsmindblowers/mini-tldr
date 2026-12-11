package app.skim.reader

/** Splits the model's "TL;DR / bullets / Verdict" output into parts the card can style. */
object SummaryFormatter {
  data class Parsed(val tldr: String, val bullets: List<String>, val verdict: String?, val reason: String?)

  private val verdictRe = Regex("(?i)(read it|skim it|skip it)")
  private val numbered = Regex("^\\d+[.)]\\s+")

  fun parse(raw: String): Parsed {
    var tldr = ""
    val bullets = ArrayList<String>()
    val loose = ArrayList<String>()
    var verdict: String? = null
    var reason: String? = null
    for (line0 in raw.lines()) {
      val line = line0.replace("**", "").trim()
      if (line.isEmpty()) continue
      val low = line.lowercase()
      when {
        low.startsWith("tl;dr") || low.startsWith("tldr") ->
          tldr = if (line.contains(':')) line.substringAfter(':').trim() else line
        low.startsWith("verdict") -> {
          val v = if (line.contains(':')) line.substringAfter(':').trim() else line
          val m = verdictRe.find(v)
          verdict = m?.value?.lowercase()?.replaceFirstChar { it.uppercase() }
          reason = v.substringAfter(" - ", v.substringAfter(" – ", "")).trim().ifEmpty { null }
        }
        line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ") -> bullets.add(line.drop(2).trim())
        numbered.containsMatchIn(line) -> bullets.add(line.replace(numbered, "").trim())
        else -> loose.add(line)
      }
    }
    if (tldr.isEmpty() && loose.isNotEmpty()) tldr = loose.joinToString(" ")
    return Parsed(tldr, bullets, verdict, reason)
  }
}
