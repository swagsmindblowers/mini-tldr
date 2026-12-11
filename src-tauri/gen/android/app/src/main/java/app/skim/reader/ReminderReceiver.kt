package app.skim.reader

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** Fires reminders as notifications and re-arms them after a reboot. */
class ReminderReceiver : BroadcastReceiver() {
  companion object {
    const val ACTION_FIRE = "app.skim.reader.REMINDER"
    private const val CHANNEL = "skim_reminders"

    fun schedule(c: Context, r: ReminderStore.R) {
      val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
      val i = Intent(c, ReminderReceiver::class.java).setAction(ACTION_FIRE).putExtra("id", r.id).putExtra("text", r.text)
      val pi = PendingIntent.getBroadcast(c, r.id, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
      am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.at, pi) // inexact: no exact-alarm permission needed
    }
  }

  override fun onReceive(c: Context, intent: Intent) {
    if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
      ReminderStore.upcoming(c).forEach { schedule(c, it) }
      return
    }
    if (intent.action != ACTION_FIRE) return
    val text = intent.getStringExtra("text") ?: "Reminder"
    val id = intent.getIntExtra("id", 0)
    val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH))
    val open = PendingIntent.getActivity(c, id, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(c)
    nm.notify(id, b.setSmallIcon(R.mipmap.ic_launcher).setContentTitle("Reminder").setContentText(text)
      .setContentIntent(open).setAutoCancel(true).build())
    ReminderStore.remove(c, id)
  }
}
