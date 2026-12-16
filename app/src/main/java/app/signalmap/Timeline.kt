package app.signalmap

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** What happened, as seen from the phone. */
object Kind {
    const val SESSION = "SESSION"   // measuring started / stopped
    const val CLOCK = "CLOCK"       // clock alignment
    const val MODE = "MODE"         // SA / NSA / LTE / 2G3G / none
    const val SERVICE = "SERVICE"   // in service / out of service
    const val REG = "REG"           // CS / PS domain registration state
    const val CELL = "CELL"         // serving cell changed
    const val AREA = "AREA"         // TAC / LAC changed
    const val IP = "IP"             // IP address changed
    const val PDU = "PDU"           // PDU session parameters
    const val CALL = "CALL"         // call state
    const val PROBE = "PROBE"       // data probe failed / recovered
    const val EVENT = "EVENT"       // no service / fallback / data failure (also on the map)
    const val INFER = "INFER"       // inferred 3GPP procedure (not real signalling)
    const val MARK = "MARK"         // tester's own marker
}

data class TimelineEntry(
    val t: Long,            // network-aligned time (ms)
    val kind: String,
    val text: String,
    val mode: String? = null,
    val session: Long = 0
)

/**
 * The phone-side "signalling trace": every change the phone can see, in order, with
 * NTP-aligned millisecond timestamps. Saved on the phone (timeline.jsonl).
 */
object Timeline {
    private const val KEEP_IN_MEMORY = 3_000
    private lateinit var dir: File
    private val lock = Mutex()
    private var loaded = false

    private val _entries = MutableStateFlow<List<TimelineEntry>>(emptyList())
    val entries: StateFlow<List<TimelineEntry>> = _entries

    /** Id of the current (or last) measuring session = its start time. */
    @Volatile var session: Long = 0L; private set

    private val file get() = File(dir, "timeline.jsonl")

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            dir = context.applicationContext.filesDir
            val all = if (file.exists()) file.readLines().mapNotNull { parse(it) } else emptyList()
            _entries.value = all.takeLast(KEEP_IN_MEMORY)
            session = all.lastOrNull { it.kind == Kind.SESSION }?.session ?: 0L
            loaded = true
        }
    }

    fun startSession(): Long {
        session = ClockSync.now()
        return session
    }

    suspend fun add(kind: String, text: String, mode: String? = null, t: Long = ClockSync.now()) =
        withContext(Dispatchers.IO) {
            val e = TimelineEntry(t, kind, text, mode, session)
            lock.withLock {
                file.appendText(json(e) + "\n")
                _entries.value = (_entries.value + e).takeLast(KEEP_IN_MEMORY)
            }
        }

    /** Entries of one session (from file, so nothing is cut off). */
    suspend fun sessionEntries(id: Long): List<TimelineEntry> = withContext(Dispatchers.IO) {
        lock.withLock { if (file.exists()) file.readLines().mapNotNull { parse(it) }.filter { it.session == id } else emptyList() }
    }

    suspend fun since(t: Long): List<TimelineEntry> = withContext(Dispatchers.IO) {
        lock.withLock { if (file.exists()) file.readLines().mapNotNull { parse(it) }.filter { it.t >= t } else emptyList() }
    }

    private fun json(e: TimelineEntry) = JSONObject().apply {
        put("t", e.t); put("k", e.kind); put("x", e.text); put("s", e.session)
        e.mode?.let { put("m", it) }
    }.toString()

    private fun parse(line: String) = try {
        val o = JSONObject(line)
        TimelineEntry(o.getLong("t"), o.getString("k"), o.getString("x"),
            if (o.has("m")) o.getString("m") else null, o.optLong("s"))
    } catch (e: Exception) { null }

    // ---------- formatting / export ----------

    fun timeLocal(t: Long): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(t))

    private fun timeUtcIso(t: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(t))

    /** CSV for spreadsheets / matching with core-network traces (UTC and local time). */
    fun toCsv(list: List<TimelineEntry>): String = buildString {
        append("time_utc,time_local,kind,mode,text\n")
        val local = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        list.forEach {
            append(timeUtcIso(it.t)).append(',')
            append(local.format(Date(it.t))).append(',')
            append(it.kind).append(',')
            append(it.mode ?: "").append(',')
            append('"').append(it.text.replace("\"", "\"\"")).append('"').append('\n')
        }
    }

    /** One-page summary text. */
    fun summary(list: List<TimelineEntry>, title: String): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        append(title).append("\n\n")
        if (list.isEmpty()) { append("(empty)\n"); return@buildString }
        val start = list.first().t; val end = list.last().t
        append("Start (local): ${fmt.format(Date(start))}\n")
        append("End   (local): ${fmt.format(Date(end))}\n")
        append("Time zone: ${TimeZone.getDefault().id}\n")
        append("Duration: ${(end - start) / 1000} s\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        ClockSync.last.value?.let {
            append("Clock: phone offset ${it.offsetMs} ms vs ${it.server} (RTT ${it.rttMs} ms); all times are corrected\n")
        } ?: append("Clock: NOT aligned (phone time used)\n")
        append("\nCounts by kind:\n")
        list.groupingBy { it.kind }.eachCount().toSortedMap().forEach { (k, v) -> append("  $k: $v\n") }
        val keyKinds = setOf(Kind.MODE, Kind.SERVICE, Kind.REG, Kind.AREA, Kind.IP, Kind.CALL, Kind.EVENT, Kind.INFER, Kind.MARK, Kind.PROBE)
        append("\nKey moments:\n")
        list.filter { it.kind in keyKinds }.forEach {
            append("  ${timeLocal(it.t)}  ${it.kind.padEnd(7)} ${it.text}\n")
        }
    }
}
