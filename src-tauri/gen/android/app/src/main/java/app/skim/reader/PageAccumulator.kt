package app.skim.reader

/** Collects text from successive screen captures while scrolling, dropping lines already seen. */
class PageAccumulator {
  private val seen = HashSet<String>()
  private val sb = StringBuilder()
  val chars: Int get() = sb.length

  /** Adds new lines in order; returns how many characters were actually new. */
  fun add(lines: List<String>): Int {
    var added = 0
    for (l in lines) {
      val t = l.trim()
      if (t.length < 2 || !seen.add(t)) continue
      sb.append(t).append('\n'); added += t.length + 1
    }
    return added
  }

  fun text(): String = sb.toString()
}
