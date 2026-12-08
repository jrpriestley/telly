package house.homehub.telly

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** A later programme to be told about when it starts: this TV's, kept across restarts. */
data class Reminder(val channel: Int, val start: Long, val name: String)

class Reminders(context: Context) {
    private val prefs = context.getSharedPreferences("reminders", Context.MODE_PRIVATE)
    private var list = load()

    fun has(channel: Int, start: Long) = list.any { it.channel == channel && it.start == start }

    fun add(r: Reminder) {
        if (!has(r.channel, r.start)) save(list + r)
    }

    fun remove(channel: Int, start: Long) = save(list.filterNot { it.channel == channel && it.start == start })

    /** The one that has started, if any; reminders long past are let go. */
    fun due(now: Long): Reminder? {
        val kept = list.filter { now - it.start < LATE_MS }
        if (kept.size != list.size) save(kept)
        return kept.filter { it.start <= now }.minByOrNull { it.start }
    }

    private fun load(): List<Reminder> = runCatching {
        val a = JSONArray(prefs.getString(KEY, "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }
            .map { Reminder(it.getInt("channel"), it.getLong("start"), it.getString("name")) }
    }.getOrDefault(emptyList())

    private fun save(next: List<Reminder>) {
        list = next
        val a = JSONArray()
        next.forEach { a.put(JSONObject().put("channel", it.channel).put("start", it.start).put("name", it.name)) }
        prefs.edit().putString(KEY, a.toString()).apply()
    }

    private companion object {
        const val KEY = "list"
        const val LATE_MS = 10 * 60_000L // still worth tuning to this long after it starts
    }
}
