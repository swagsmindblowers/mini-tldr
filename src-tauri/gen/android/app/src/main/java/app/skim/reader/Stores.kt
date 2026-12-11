package app.skim.reader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Everything the assistant remembers lives in small JSON files on the phone. Nothing leaves the device. */
object PageStore {
  @Volatile var text: String = ""
  @Volatile var label: String = ""
  @Volatile var openChat = false
  fun set(label: String, text: String) { this.label = label; this.text = text }
  fun clear() { text = ""; label = "" }
}

private fun readArr(f: File): JSONArray = try { if (f.exists()) JSONArray(f.readText()) else JSONArray() } catch (e: Exception) { JSONArray() }

object NoteStore {
  private fun file(c: Context) = File(c.filesDir, "notes.json")
  @Synchronized fun all(c: Context): List<String> = readArr(file(c)).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("text") } }
  @Synchronized fun add(c: Context, text: String) {
    val a = readArr(file(c)); a.put(JSONObject().put("text", text).put("ts", System.currentTimeMillis())); file(c).writeText(a.toString())
  }
  /** 1-based index as the user sees it. */
  @Synchronized fun delete(c: Context, index: Int): String? {
    val a = readArr(file(c)); if (index < 1 || index > a.length()) return null
    val gone = a.getJSONObject(index - 1).getString("text")
    val out = JSONArray(); for (i in 0 until a.length()) if (i != index - 1) out.put(a.get(i))
    file(c).writeText(out.toString()); return gone
  }
}

object ReminderStore {
  data class R(val id: Int, val at: Long, val text: String)
  private fun file(c: Context) = File(c.filesDir, "reminders.json")
  @Synchronized fun all(c: Context): List<R> = readArr(file(c)).let { a ->
    (0 until a.length()).map { val o = a.getJSONObject(it); R(o.getInt("id"), o.getLong("at"), o.getString("text")) }
  }
  @Synchronized fun add(c: Context, at: Long, text: String): R {
    val r = R((System.currentTimeMillis() % 1_000_000_000L).toInt(), at, text)
    val a = readArr(file(c)); a.put(JSONObject().put("id", r.id).put("at", r.at).put("text", r.text)); file(c).writeText(a.toString()); return r
  }
  @Synchronized fun remove(c: Context, id: Int) {
    val a = readArr(file(c)); val out = JSONArray()
    for (i in 0 until a.length()) if (a.getJSONObject(i).getInt("id") != id) out.put(a.get(i))
    file(c).writeText(out.toString())
  }
  @Synchronized fun upcoming(c: Context): List<R> = all(c).filter { it.at > System.currentTimeMillis() }.sortedBy { it.at }
}

object ChatStore {
  private fun file(c: Context) = File(c.filesDir, "chat.json")
  @Synchronized fun load(c: Context): MutableList<ChatPrompt.Msg> = readArr(file(c)).let { a ->
    (0 until a.length()).map { val o = a.getJSONObject(it); ChatPrompt.Msg(o.getString("role"), o.getString("text")) }.toMutableList()
  }
  @Synchronized fun save(c: Context, msgs: List<ChatPrompt.Msg>) {
    val a = JSONArray(); msgs.takeLast(200).forEach { a.put(JSONObject().put("role", it.role).put("text", it.text)) }
    file(c).writeText(a.toString())
  }
  @Synchronized fun clear(c: Context) { file(c).delete() }
}
