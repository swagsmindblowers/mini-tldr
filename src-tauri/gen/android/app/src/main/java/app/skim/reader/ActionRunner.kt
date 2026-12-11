package app.skim.reader

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Carries out an [Action] with ordinary Android intents and returns what to tell the user. */
object ActionRunner {
  private fun go(c: Context, i: Intent): Boolean = try { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (e: Exception) { false }

  private fun nice(at: Long): String = SimpleDateFormat("EEE d MMM, h:mm a", Locale.getDefault()).format(Date(at))

  fun run(c: Context, a: Action): String = when (a) {
    is Action.Help -> Router.HELP
    is Action.Say -> a.text
    is Action.Timer -> {
      val i = Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, a.seconds).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
      val mins = a.seconds / 60; val s = a.seconds % 60
      val human = if (mins > 0) "$mins min" + (if (s > 0) " $s s" else "") else "$s s"
      if (go(c, i)) "Timer set for $human." else "I couldn't reach your clock app to set that timer."
    }
    is Action.Alarm -> {
      val i = Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, a.hour).putExtra(AlarmClock.EXTRA_MINUTES, a.minute)
        .putExtra(AlarmClock.EXTRA_MESSAGE, a.label).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
      val t = String.format(Locale.getDefault(), "%d:%02d", a.hour, a.minute)
      if (go(c, i)) "Alarm set for $t." else "I couldn't reach your clock app to set that alarm."
    }
    is Action.Remind -> {
      val r = ReminderStore.add(c, a.atMillis, a.text)
      ReminderReceiver.schedule(c, r)
      "Okay, I'll remind you on ${nice(a.atMillis)}: ${a.text}"
    }
    is Action.RemindersList -> {
      val l = ReminderStore.upcoming(c)
      if (l.isEmpty()) "You have no upcoming reminders." else "Upcoming reminders:\n" + l.joinToString("\n") { "• ${nice(it.at)}: ${it.text}" }
    }
    is Action.NoteAdd -> { NoteStore.add(c, a.text); "Saved to your notes: ${a.text}" }
    is Action.NoteList -> {
      val l = NoteStore.all(c)
      if (l.isEmpty()) "You have no notes yet. Say “note: …” to add one." else "Your notes:\n" + l.mapIndexed { i, n -> "${i + 1}. $n" }.joinToString("\n")
    }
    is Action.NoteDelete -> NoteStore.delete(c, a.index)?.let { "Deleted note ${a.index}: $it" } ?: "There's no note ${a.index}."
    is Action.OpenApp -> openApp(c, a.name)
    is Action.Navigate ->
      if (go(c, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(a.query))))) "Opening maps for “${a.query}”." else "I couldn't find a maps app."
    is Action.Search ->
      if (go(c, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(a.query))))) "Searching the web for “${a.query}”." else "I couldn't open a browser."
    is Action.Call -> {
      val digits = a.target.filter { it.isDigit() || it == '+' }
      if (digits.count { it.isDigit() } >= 3) {
        if (go(c, Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(digits))))) "Opening the dialer for $digits. Tap call to place it." else "I couldn't open the dialer."
      } else {
        if (go(c, Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI))) "I opened your contacts. Find “${a.target}” and tap their number to call." else "I couldn't open your contacts."
      }
    }
  }

  private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]"), "")

  /** The installed launcher app best matching [name], or null. */
  fun findApp(c: Context, name: String): android.content.pm.ResolveInfo? {
    val pm = c.packageManager
    val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val want = norm(name.removePrefix("the ").removeSuffix(" app"))
    if (want.isEmpty()) return null
    var best: Pair<Int, android.content.pm.ResolveInfo>? = null
    for (r in pm.queryIntentActivities(main, 0)) {
      val label = norm(r.loadLabel(pm).toString())
      val score = when {
        label == want -> 3
        label.startsWith(want) -> 2
        label.contains(want) || (label.length > 2 && want.contains(label)) -> 1
        else -> 0
      }
      if (score > 0 && (best == null || score > best.first)) best = score to r
    }
    return best?.second
  }

  private fun openApp(c: Context, name: String): String {
    val pm = c.packageManager
    val r = findApp(c, name) ?: return "I couldn't find an app called “$name”."
    val i = pm.getLaunchIntentForPackage(r.activityInfo.packageName) ?: return "I couldn't open “$name”."
    return if (go(c, i)) "Opening ${r.loadLabel(pm)}." else "I couldn't open “$name”."
  }
}
