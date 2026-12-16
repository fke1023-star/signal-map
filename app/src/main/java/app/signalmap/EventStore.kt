package app.signalmap

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Network events seen from the phone (the outcome of core-network procedures). */
object EventType {
    const val NO_SERVICE = "NO_SERVICE"        // out of service / emergency only; duration in seconds
    const val FALLBACK = "FALLBACK"            // 5G SA -> NSA/LTE/2G3G, NSA -> LTE, LTE -> 2G/3G
    const val DATA_FAIL = "DATA_FAIL"          // radio looks fine but mobile data does not work
    const val PDU_CHANGE = "PDU_CHANGE"        // new or changed PDU session parameters
}

data class NetEvent(
    val type: String,
    val cellLat: String?,          // null when there was no GPS fix
    val cellLon: String?,
    val mcc: String?,
    val mnc: String?,
    val operatorName: String?,
    val fromMode: String? = null,
    val toMode: String? = null,
    val rsrp: Int? = null,
    val durationSec: Int? = null,
    val detail: String? = null,
    val time: Long = System.currentTimeMillis()
) {
    val plmn get() = if (mcc != null && mnc != null) "$mcc-$mnc" else null
}

/** Saved on the phone first (events_all.jsonl), and queued for upload (events_pending.jsonl). */
object EventStore {
    private const val KEEP = 5_000
    private lateinit var dir: File
    private val lock = Mutex()
    private var loaded = false

    private val _events = MutableStateFlow<List<NetEvent>>(emptyList())
    val events: StateFlow<List<NetEvent>> = _events

    private val allFile get() = File(dir, "events_all.jsonl")
    private val pendingFile get() = File(dir, "events_pending.jsonl")

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            dir = context.applicationContext.filesDir
            _events.value = if (allFile.exists()) allFile.readLines().mapNotNull { fromJson(it) }.takeLast(KEEP) else emptyList()
            loaded = true
        }
    }

    suspend fun add(e: NetEvent) = withContext(Dispatchers.IO) {
        lock.withLock {
            val line = toJson(e).toString() + "\n"
            allFile.appendText(line)
            pendingFile.appendText(line)
            _events.value = (_events.value + e).takeLast(KEEP)
        }
    }

    suspend fun pending(): List<NetEvent> = withContext(Dispatchers.IO) {
        lock.withLock { if (pendingFile.exists()) pendingFile.readLines().mapNotNull { fromJson(it) } else emptyList() }
    }

    suspend fun dropPending(n: Int) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!pendingFile.exists()) return@withLock
            pendingFile.writeText(pendingFile.readLines().drop(n).joinToString("") { "$it\n" })
        }
    }

    private fun toJson(e: NetEvent) = JSONObject().apply {
        put("type", e.type)
        e.cellLat?.let { put("la", it) }; e.cellLon?.let { put("lo", it) }
        e.mcc?.let { put("mcc", it) }; e.mnc?.let { put("mnc", it) }
        e.operatorName?.let { put("op", it) }
        e.fromMode?.let { put("from", it) }; e.toMode?.let { put("to", it) }
        e.rsrp?.let { put("rsrp", it) }; e.durationSec?.let { put("dur", it) }
        e.detail?.let { put("detail", it) }
        put("t", e.time)
    }

    private fun fromJson(line: String): NetEvent? = try {
        val o = JSONObject(line)
        fun str(k: String) = if (o.has(k)) o.getString(k) else null
        fun int(k: String) = if (o.has(k)) o.getInt(k) else null
        NetEvent(
            o.getString("type"), str("la"), str("lo"), str("mcc"), str("mnc"), str("op"),
            str("from"), str("to"), int("rsrp"), int("dur"), str("detail"), o.getLong("t")
        )
    } catch (e: Exception) {
        null
    }
}
