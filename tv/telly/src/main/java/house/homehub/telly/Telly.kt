package house.homehub.telly

import kotlin.math.min
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A channel in this room's lineup. [kind]: own, network, series, movies or mixed. */
/** A channel; [group] names the run of channels it's in, shown in the guide ("" for none). */
data class Channel(
    val number: Int,
    val name: String,
    val kind: String = "own",
    val group: String = "",
    val key: String = "", // a live or Pluto channel's, for liking it
)

/** The kind of the guide's On demand row, channel 0: what's playing or kept on demand. */
const val ON_DEMAND = "demand"

/** A film or series in the Library. [first] is what Play starts: the film, or S1 E1. */
data class Shelved(
    val id: String,
    val kind: String,
    val name: String,
    val year: Int,
    val rating: String,
    val added: String,
    val runtimeMs: Long,
    val seasons: Int,
    val first: String,
    val overview: String,
    val genres: List<String>,
    val note: String = "", // in place of the facts: where Continue left it
    val progress: Float = -1f, // in Continue: how far in, 0..1; -1: not started
    val group: String = "", // in Continue: Movies or Shows, a heading over each
) {
    val detail get() = note.ifEmpty { facts }
    private val facts get() = listOfNotNull(
        year.takeIf { it > 0 }?.toString(),
        rating.ifEmpty { null },
        if (kind == "series") "$seasons season${if (seasons == 1) "" else "s"}"
        else runtimeMs.takeIf { it > 0 }?.let { "${it / 60_000} min" },
    ).joinToString("  ·  ")
}

data class Tab(val name: String, val numbers: List<Int>, val favourites: Boolean = false)

data class Lineup(
    val room: String,
    val version: String,
    val jellyfin: String, // Jellyfin as the TV reaches it, for art
    val channels: List<Channel>,
    val tabs: List<Tab>, // never empty: the first is the default
    val server: String = "", // homehub's telly version
    val synced: Long = 0, // homehub's last good sync (ms); 0: not known
    val problem: String = "", // what's wrong with homehub's syncs, if anything
)

/** One channel's row in the guide. */
data class GuideRow(val channel: Channel, val airings: List<Airing>)

private const val LIBRARY_KEPT_MS = 10 * 60_000L

data class Guide(val from: Long, val to: Long, val rows: List<GuideRow>)

/** One airing in the schedule; times are epoch milliseconds, homehub's clock. */
data class Airing(
    val start: Long,
    val end: Long,
    val kind: String,
    val title: String, // the film or series: its art
    val item: String,
    val label: String,
    val name: String,
    val series: String,
    val season: Int,
    val episode: Int,
    val year: Int,
    val rating: String,
    val through: String = "", // a guide cell of several short episodes: its last
) {
    val isOff get() = kind == "off"
}

/** How to play an airing: a Jellyfin URL, and where in the programme it begins. */
data class Play(
    val method: String,
    val url: String,
    val seekable: Boolean,
    val startsAtMs: Long,
    val fps: Float,
) {
    /** A broadcaster's own stream: played at its live point, with no schedule to follow. */
    val isStream get() = method == "live"
}

/** Whether [now] is a live channel's stream (not on demand). */
fun isStream(now: Now?, demand: Any?) = demand == null && now?.play?.isStream == true

data class Now(
    val channel: Channel,
    val offsetMs: Long,
    val airing: Airing,
    val previous: Airing?,
    val next: Airing?,
    val after: Airing?, // the one after next
    val creditsMs: Long, // into the programme, where its end credits start; 0: not known
    val play: Play?,
    val introStartMs: Long = 0, // its opening titles; 0, 0: not known
    val introEndMs: Long = 0,
)

/** Something this room left part-way (Continue watching), or an item played on demand. */
data class Watchable(
    val item: String,
    val title: String, // the film or series: its art
    val kind: String,
    val name: String,
    val series: String,
    val season: Int,
    val episode: Int,
    val year: Int,
    val rating: String,
    val runtimeMs: Long,
    val creditsMs: Long,
    val positionMs: Long,
    val source: String = "", // in Continue: "jellyfin" (on demand), "channel" or "next"
    val introStartMs: Long = 0,
    val introEndMs: Long = 0,
    val at: Long = 0, // when it (or its show) was last played; 0: not known
) {
    val heading get() = if (kind == "episode") series else name
    val detail get() = if (kind == "episode") "S$season E$episode  $name" else if (year > 0) "$year" else ""
}

/** An item on demand: where to start, and how to play it. */
data class Demand(val item: Watchable, val offsetMs: Long, val play: Play?)

class TellyError(val status: Int, message: String) : IOException(message)

/**
 * telly's API on homehub (spec, "Interfaces"). Blocking calls: run them off the main
 * thread. Each answer's server_time keeps [serverNow] on homehub's clock, so a TV whose
 * own clock is out still shows the right second.
 */
/**
 * homehub's API. With [cache], the lineup and guide are kept on the TV, so when homehub
 * can't be reached the TV carries on from them and plays straight from Jellyfin.
 */
class Telly(private val base: String, private val key: String, private val cache: File? = null) {
    @Volatile private var skewMs = 0L
    @Volatile var hidden: () -> Set<String> = { emptySet() } // channel kinds this TV leaves out

    /** True while answers come from the TV's last copy; told to [onOffline] on change. */
    @Volatile var offline = false
        private set
    @Volatile var onOffline: ((Boolean) -> Unit)? = null

    fun serverNow(): Long = System.currentTimeMillis() + skewMs

    fun lineup(): Lineup {
        val json = get("/api/lineup")
        val list = json.getJSONArray("channels")
        val channels = (0 until list.length()).map { i ->
            val c = list.getJSONObject(i)
            Channel(c.getInt("number"), c.getString("name"), c.optString("kind", "own"), c.optString("group"),
                c.optString("key"))
        }.let { all -> hidden().let { out -> all.filter { it.kind !in out } } }
        val known = channels.map { it.number }.toSet()
        val views = json.optJSONArray("views")
        val tabs = (0 until (views?.length() ?: 0)).map { i ->
            val view = views!!.getJSONObject(i)
            val list = view.getJSONArray("channels")
            Tab(view.getString("name"), (0 until list.length()).map { list.getInt(it) }.filter { it in known },
                view.optBoolean("favourites"))
        }.filter { it.numbers.isNotEmpty() || it.favourites }
        return Lineup(json.getString("room"), json.getString("version"),
            json.optString("jellyfin"), channels,
            tabs.ifEmpty { listOf(Tab("All channels", channels.map { it.number })) }, json.optString("telly"),
            json.optLong("synced"), if (json.isNull("problem")) "" else json.optString("problem"))
    }

    /** The next [hours] of every channel in [lineup] (the guide keeps this in memory). */
    /** From the half-hour before [at] (default now), so its programmes show from their start. */
    fun guide(lineup: Lineup, hours: Int, at: Long? = null): Guide {
        val from = min(at ?: Long.MAX_VALUE, serverNow()).let { it - it % (30 * 60_000L) - 30 * 60_000L }
        val json = get("/api/guide?from=$from&hours=$hours", readTimeoutMs = 20_000)
        val byNumber = lineup.channels.associateBy { it.number }
        val list = json.getJSONArray("channels")
        val rows = (0 until list.length()).mapNotNull { i ->
            val row = list.getJSONObject(i)
            val channel = byNumber[row.getInt("number")] ?: return@mapNotNull null
            val airings = row.getJSONArray("airings")
            GuideRow(channel, (0 until airings.length()).map { airing(airings.getJSONObject(it))!! })
        }
        return Guide(json.getLong("from"), json.getLong("to"), rows)
    }

    /** An item's description, for the guide's details. */
    fun about(item: String): String = get("/api/about?item=$item").optString("overview")

    fun now(channel: Channel, at: Long?): Now {
        val json = try {
            get("/api/now?ch=${channel.number}" + (at?.let { "&at=$it" } ?: ""))
        } catch (e: IOException) {
            if (e is TellyError) throw e
            return offlineNow(channel, at) ?: throw e
        }
        val got = Now(
            channel,
            json.getLong("offset_ms"),
            airing(json.getJSONObject("airing"))!!,
            airing(json.optJSONObject("previous")),
            airing(json.optJSONObject("next")),
            airing(json.optJSONObject("after")),
            json.optLong("credits_ms"),
            play(json.optJSONObject("play")),
            json.optLong("intro_start_ms"),
            json.optLong("intro_end_ms"),
        )
        got.play?.takeIf { it.method == "direct" }?.let { keepJellyfin(it.url) }
        return got
    }

    /** What the kept guide has on [channel] at [at], played straight from Jellyfin. */
    private fun offlineNow(channel: Channel, at: Long?): Now? {
        val guide = cache?.let { File(it, GUIDE) }?.takeIf { it.exists() } ?: return null
        val jellyfin = File(cache, JELLYFIN).takeIf { it.exists() }?.let { JSONObject(it.readText()) } ?: return null
        val rows = JSONObject(guide.readText()).getJSONArray("channels")
        val row = (0 until rows.length()).map { rows.getJSONObject(it) }
            .firstOrNull { it.getInt("number") == channel.number } ?: return null
        val list = row.getJSONArray("airings")
        val airings = (0 until list.length()).map { airing(list.getJSONObject(it))!! }
        val t = at ?: serverNow()
        val i = airings.indexOfFirst { it.start <= t && t < it.end }.takeIf { it >= 0 } ?: return null
        val a = airings[i]
        val url = "${jellyfin.getString("base")}/Videos/${a.item}/stream?static=true" +
            "&mediaSourceId=${a.item}&api_key=${jellyfin.getString("key")}"
        setOffline(true)
        return Now(channel, t - a.start, a, airings.getOrNull(i - 1), airings.getOrNull(i + 1),
            airings.getOrNull(i + 2), 0, if (a.isOff || a.item.isEmpty()) null else Play("direct", url, true, 0, 0f))
    }

    private fun keepJellyfin(url: String) {
        val dir = cache ?: return
        val apiKey = Regex("[?&]api_key=([^&]+)").find(url)?.groupValues?.get(1) ?: return
        val kept = JSONObject().put("base", url.substringBefore("/Videos/")).put("key", apiKey).toString()
        val file = File(dir, JELLYFIN)
        if (!file.exists() || file.readText() != kept) runCatching { file.writeText(kept) }
    }

    private fun setOffline(now: Boolean) {
        if (offline == now) return
        offline = now
        onOffline?.invoke(now)
    }

    /** Continue watching: what this room left part-way, newest first. */
    fun resume(): List<Watchable> {
        val list = get("/api/resume").getJSONArray("items")
        return (0 until list.length()).map { watchable(list.getJSONObject(it)) }
    }

    /** [item] on demand, from [atMs] into it. */
    fun demand(item: String, atMs: Long): Demand {
        val json = get("/api/play?item=$item&at=$atMs")
        return Demand(watchable(json.getJSONObject("item")), json.getLong("offset_ms"),
            play(json.optJSONObject("play")))
    }

    /** A playing TV's report: [positionMs] into [item], [playedMs] played since the last. */
    fun progress(item: String, channel: Int?, positionMs: Long, playedMs: Long) {
        post("/api/progress", mapOf("item" to item, "ch" to (channel?.toString() ?: ""),
            "position_ms" to positionMs.toString(), "played_ms" to playedMs.toString()))
    }

    private var libraryKept: Pair<Long, List<Shelved>>? = null

    /** Every film and series, for the Library: one fetch for the doors and the shelves. */
    @Synchronized
    fun library(): List<Shelved> {
        libraryKept?.let { (at, list) -> if (System.currentTimeMillis() - at < LIBRARY_KEPT_MS) return list }
        val list = get("/api/library", readTimeoutMs = 20_000).getJSONArray("titles")
        return (0 until list.length()).map { i ->
            val t = list.getJSONObject(i)
            Shelved(t.getString("id"), t.getString("kind"), t.getString("name"), t.optInt("year"),
                t.optString("rating"), t.optString("added"), t.optLong("runtime_ms"), t.optInt("seasons"),
                t.optString("first"), t.optString("overview"),
                t.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.getString(it) } } ?: emptyList())
        }.also { libraryKept = System.currentTimeMillis() to it }
    }

    /** A title's page: details, cast, crew, similar titles, seasons, whether it's liked. */
    fun title(id: String): JSONObject = get("/api/title?id=$id", readTimeoutMs = 20_000)

    fun episodes(series: String, season: Int): org.json.JSONArray =
        get("/api/episodes?series=$series&season=$season").getJSONArray("episodes")

    /** Whether [item]'s film or series is one of the house's favourites. */
    fun liked(item: String): Boolean =
        get("/api/liked?item=${java.net.URLEncoder.encode(item, "UTF-8")}").optBoolean("liked")

    fun like(item: String, on: Boolean) {
        post("/api/favourite", mapOf("item" to item, "on" to if (on) "1" else "0"))
    }

    /** For the Library's long-press menu: whether [item] is played, and its title liked. */
    fun state(item: String): Pair<Boolean, Boolean> =
        get("/api/state?item=$item").let { it.optBoolean("played") to it.optBoolean("liked") }

    /** Jellyfin's played mark for a film, episode or whole series. */
    fun watched(item: String, played: Boolean) {
        post("/api/watched", mapOf("item" to item, "played" to if (played) "1" else "0"))
    }

    fun watchedSeason(series: String, season: Int, played: Boolean) {
        post("/api/watched", mapOf("series" to series, "season" to season.toString(), "played" to if (played) "1" else "0"))
    }

    fun forget(item: String) {
        post("/api/forget", mapOf("item" to item))
    }

    private fun post(path: String, form: Map<String, String>) {
        val body = form.entries.joinToString("&") {
            "${it.key}=${java.net.URLEncoder.encode(it.value, "UTF-8")}"
        }.toByteArray()
        val conn = open(path, 10_000)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode !in 200..299) throw TellyError(conn.responseCode, "telly $path")
        } finally {
            conn.disconnect()
        }
    }

    private fun play(json: JSONObject?): Play? = json?.let {
        Play(it.getString("method"), it.getString("url"), it.optBoolean("seekable"),
            it.optLong("starts_at_ms"), fps(it.opt("fps")))
    }

    private fun watchable(it: JSONObject) = Watchable(
        it.getString("item"), it.optString("title"), it.optString("kind"), it.optString("name"),
        it.optString("series"), it.optInt("season"), it.optInt("episode"), it.optInt("year"),
        it.optString("rating"), it.optLong("runtime_ms"), it.optLong("credits_ms"),
        it.optLong("position_ms"), it.optString("from"),
        it.optLong("intro_start_ms"), it.optLong("intro_end_ms"), it.optLong("at"),
    )

    /** The episode after [item] in its series, or null. */
    fun next(item: String): Watchable? =
        get("/api/next?item=$item").optJSONObject("next")?.let { watchable(it) }

    /** Waits (up to about a minute) for the schedules to change; the new version, if they did. */
    fun changedSince(version: String): String? {
        val json = get("/api/events?version=$version", readTimeoutMs = 75_000)
        return if (json.optBoolean("changed")) json.getString("version") else null
    }

    fun bytes(path: String): ByteArray {
        val conn = open(path, 15_000)
        try {
            if (conn.responseCode != 200) throw TellyError(conn.responseCode, "telly $path")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun get(path: String, readTimeoutMs: Int = 10_000): JSONObject {
        val kept = cache?.let { dir ->
            when {
                path.startsWith("/api/lineup") -> File(dir, LINEUP)
                path.startsWith("/api/guide") -> File(dir, GUIDE)
                else -> null
            }
        }
        val json = try {
            fetch(path, readTimeoutMs)
        } catch (e: IOException) {
            if (e is TellyError || kept == null || !kept.exists()) throw e
            setOffline(true)
            return JSONObject(kept.readText())
        }
        setOffline(false)
        kept?.let { f -> runCatching { File(f.path + ".new").apply { writeText(json.toString()) }.renameTo(f) } }
        return json
    }

    private fun fetch(path: String, readTimeoutMs: Int): JSONObject {
        val conn = open(path, readTimeoutMs)
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val why = runCatching { JSONObject(text).optString("error") }.getOrNull()
                throw TellyError(code, why ?: "telly answered $code")
            }
            val json = JSONObject(text)
            if (json.has("server_time")) {
                skewMs = json.getLong("server_time") - System.currentTimeMillis()
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    private fun open(path: String, readTimeoutMs: Int): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = readTimeoutMs
            setRequestProperty("Authorization", "Bearer $key")
        }

    private fun airing(json: JSONObject?): Airing? = json?.let {
        Airing(
            it.getLong("start"), it.getLong("end"), it.getString("kind"), it.optString("title"),
            it.optString("item"),
            it.optString("label"), it.optString("name"), it.optString("series"),
            it.optInt("season"), it.optInt("episode"), it.optInt("year"), it.optString("rating"),
        )
    }

    /** Jellyfin's frame rate, a number or "24000/1001"-style text; 0 when unknown. */
    private fun fps(value: Any?): Float = when (value) {
        is Number -> value.toFloat()
        is String -> value.split("/").let { p ->
            if (p.size == 2) (p[0].toFloatOrNull() ?: 0f) / (p[1].toFloatOrNull() ?: 1f)
            else value.toFloatOrNull() ?: 0f
        }
        else -> 0f
    }

    private companion object {
        const val LINEUP = "lineup.json"
        const val GUIDE = "guide.json"
        const val JELLYFIN = "jellyfin.json"
    }
}
