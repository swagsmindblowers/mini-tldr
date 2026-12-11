package app.skim.reader

import java.util.Calendar
import java.util.TimeZone

/** Understands the few time phrases a phone assistant needs: "in 10 minutes", "at 5pm", "tomorrow 9:30". */
object TimeParser {
  data class Found(val millis: Long, val start: Int, val end: Int)

  private val unit = "(seconds?|secs?|minutes?|mins?|hours?|hrs?|days?)"
  private val rel = Regex("\\b(?:in\\s+)?(\\d+(?:\\.\\d+)?|an?|half an?)\\s*$unit\\b", RegexOption.IGNORE_CASE)
  private val relIn = Regex("\\bin\\s+(\\d+(?:\\.\\d+)?|an?|half an?)\\s*$unit\\b", RegexOption.IGNORE_CASE)
  private val clock = Regex("\\b(?:at\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)\\b|\\bat\\s+(\\d{1,2})(?::(\\d{2}))?\\b|\\b([01]?\\d|2[0-3]):([0-5]\\d)\\b", RegexOption.IGNORE_CASE)
  private val day = Regex("\\b(tomorrow|tonight|today|this evening|this morning|this afternoon)\\b", RegexOption.IGNORE_CASE)

  private fun amount(s: String): Double = when {
    s.startsWith("half") -> 0.5
    s.equals("a", true) || s.equals("an", true) -> 1.0
    else -> s.toDouble()
  }

  private fun unitSeconds(u: String): Double = when {
    u.startsWith("s") -> 1.0
    u.startsWith("m") -> 60.0
    u.startsWith("h") -> 3600.0
    else -> 86400.0
  }

  /** A duration anywhere in the text ("10 minute", "an hour", "1.5 hours"), in seconds. */
  fun durationSeconds(text: String): Int? {
    val m = rel.find(text) ?: return null
    val secs = amount(m.groupValues[1]) * unitSeconds(m.groupValues[2].lowercase())
    return if (secs >= 1) secs.toInt() else null
  }

  /** A clock time anywhere in the text, as hour/minute (24h). */
  fun clockTime(text: String): Pair<Int, Int>? {
    val m = clock.find(text) ?: return null
    val g = m.groupValues
    return when {
      g[3].isNotEmpty() -> {
        var h = g[1].toInt() % 12; if (g[3].lowercase().startsWith("p")) h += 12
        if (g[1].toInt() > 12) return null
        h to (g[2].ifEmpty { "0" }.toInt())
      }
      g[4].isNotEmpty() -> { val h = g[4].toInt(); if (h > 23) null else h to g[5].ifEmpty { "0" }.toInt() }
      g[6].isNotEmpty() -> g[6].toInt() to g[7].toInt()
      else -> null
    }
  }

  /** Finds the first time expression and the moment it refers to. */
  fun find(text: String, now: Long, zone: TimeZone = TimeZone.getDefault()): Found? {
    relIn.find(text)?.let { m ->
      val secs = amount(m.groupValues[1]) * unitSeconds(m.groupValues[2].lowercase())
      return Found(now + (secs * 1000).toLong(), m.range.first, m.range.last + 1)
    }
    val d = day.find(text)
    val c = clock.find(text)
    if (c == null && d == null) return null
    val cal = Calendar.getInstance(zone).apply { timeInMillis = now; set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
    var start = c?.range?.first ?: d!!.range.first
    var end = c?.range?.last?.plus(1) ?: (d!!.range.last + 1)
    if (d != null) { start = minOf(start, d.range.first); end = maxOf(end, d.range.last + 1) }
    val word = d?.value?.lowercase()
    var hour = 9; var minute = 0
    if (c != null) clockTime(text)?.let { hour = it.first; minute = it.second }
    else when (word) { "tonight" -> hour = 20; "this evening" -> hour = 18; "this afternoon" -> hour = 15; "this morning" -> hour = 9 }
    // a bare "at 5" with no am/pm: assume the next 5 o'clock
    cal.set(Calendar.HOUR_OF_DAY, hour); cal.set(Calendar.MINUTE, minute)
    if (word == "tomorrow") cal.add(Calendar.DAY_OF_YEAR, 1)
    else if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
    return Found(cal.timeInMillis, start, end)
  }
}
