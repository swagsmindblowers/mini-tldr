package app.skim.reader

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class Action {
  data class Timer(val seconds: Int) : Action()
  data class Alarm(val hour: Int, val minute: Int, val label: String) : Action()
  data class Remind(val atMillis: Long, val text: String) : Action()
  data class NoteAdd(val text: String) : Action()
  object NoteList : Action()
  data class NoteDelete(val index: Int) : Action()
  object RemindersList : Action()
  data class OpenApp(val name: String) : Action()
  data class Navigate(val query: String) : Action()
  data class Search(val query: String) : Action()
  data class Call(val target: String) : Action()
  data class Say(val text: String) : Action()
  object Help : Action()
}

/**
 * Turns plain phrases into actions with rules, because a 0.5B model cannot call tools reliably.
 * Anything that does not match returns null and is answered by the language model instead.
 */
object Router {
  const val HELP = "Here's what I can do:\n" +
    "• “Set a timer for 10 minutes”\n• “Wake me at 7:30”\n• “Remind me to call Sam at 5pm” (or “in 2 hours”)\n" +
    "• “Note: buy milk”, “show my notes”, “delete note 2”\n• “Open Spotify”\n• “Navigate to the nearest pharmacy”\n" +
    "• “Search for tide times”\n• “Call 555 0100”\n• Ask about the page you just skimmed, or chat about anything else."

  private fun clean(s: String) = s.trim().trimEnd('.', '!', '?', ',').trim()

  fun parse(raw: String, now: Long = System.currentTimeMillis()): Action? {
    val t = clean(raw)
    val l = t.lowercase()
    if (l.isEmpty()) return null

    if (Regex("^(?:help|what can you do|what do you do|commands)\\b").containsMatchIn(l)) return Action.Help

    if (Regex("^what(?:'s| is) the time|^what time is it|^time now").containsMatchIn(l))
      return Action.Say("It's " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(now)) + ".")
    if (Regex("^what(?:'s| is) (?:the )?(?:date|day)|^what day is it|^today's date").containsMatchIn(l))
      return Action.Say("Today is " + SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date(now)) + ".")

    // timers
    if (Regex("\\btimer\\b").containsMatchIn(l) || Regex("^(?:count ?down|time) (?:for )?\\d").containsMatchIn(l)) {
      TimeParser.durationSeconds(l)?.let { return Action.Timer(it) }
    }

    // reminders (before alarms: "remind me ... at 5pm")
    Regex("^(?:please )?(?:remind me|set a reminder|reminder)\\s*(?:to |about |that )?(.*)$").find(l)?.let { m ->
      val body = m.groupValues[1]
      if (Regex("^(?:list|show|what)").containsMatchIn(body) || body.isEmpty() && l.contains("reminders")) return Action.RemindersList
      val f = TimeParser.find(body, now)
      if (f != null) {
        val what = (body.substring(0, f.start) + " " + body.substring(f.end)).replace(Regex("\\s+"), " ").trim()
          .removePrefix("to ").removePrefix("about ").trim().trimEnd(',', ' ')
        // keep the user's original casing for the text where possible
        val orig = original(t, what)
        return Action.Remind(f.millis, if (orig.isEmpty()) "Reminder" else orig)
      }
    }
    if (Regex("^(?:show|list|what are|what're)(?: me)?(?: my| the| all)? reminders").containsMatchIn(l)) return Action.RemindersList

    // alarms
    if (Regex("\\balarm\\b|^wake me|^wake up me").containsMatchIn(l)) {
      TimeParser.clockTime(l)?.let { (h, m) -> return Action.Alarm(h, m, "Skim") }
    }

    // notes
    Regex("^delete note\\s+(\\d+)").find(l)?.let { return Action.NoteDelete(it.groupValues[1].toInt()) }
    if (Regex("^(?:show|list|read|open|what are|what're)(?: me)?(?: my| the| all)? notes").containsMatchIn(l) || l == "my notes" || l == "notes")
      return Action.NoteList
    Regex("^(?:(?:please )?(?:add|take|make|save|write)(?: a| down a)? note|note|remember that|remember)\\s*(?:to|that|:|-)?\\s*(.+)$").find(l)?.let { m ->
      val txt = original(t, m.groupValues[1])
      if (txt.isNotEmpty()) return Action.NoteAdd(txt)
    }

    // phone actions
    // "walk the dog" / "drive me crazy" must stay chat, so the movement verbs need an explicit "to"
    Regex("^(?:navigate|directions|route)(?: me)?(?: to| towards)?\\s+(.+)$").find(l)?.let { return Action.Navigate(original(t, it.groupValues[1])) }
    Regex("^(?:take me|drive|walk)(?: me)?\\s+(?:to|towards)\\s+(.+)$").find(l)?.let { return Action.Navigate(original(t, it.groupValues[1])) }
    Regex("^how do i get to\\s+(.+)$").find(l)?.let { return Action.Navigate(original(t, it.groupValues[1])) }
    Regex("^(?:search(?: the web| online| google)?(?: for)?|google|look up|web search)\\s+(.+)$").find(l)?.let { return Action.Search(original(t, it.groupValues[1])) }
    Regex("^(?:call|dial|phone|ring)\\s+(?!(?:me|it|this|that|them|him|her|us|you|my|a|an|the)\\b)(.+)$").find(l)?.let { return Action.Call(original(t, it.groupValues[1])) }
    Regex("^(?:open|launch)\\s+(?!(?:it|this|that|them|up|my|a|an)\\b)(.+)$").find(l)?.let { return Action.OpenApp(original(t, it.groupValues[1])) }
    return null
  }

  /** Finds [lowerPart] inside [text] ignoring case so replies keep the user's own capitalisation. */
  private fun original(text: String, lowerPart: String): String {
    val i = text.lowercase().indexOf(lowerPart.lowercase())
    return if (i >= 0 && lowerPart.isNotEmpty()) text.substring(i, i + lowerPart.length) else lowerPart
  }
}
