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

/** One speed test, tied to a ~100 m grid cell. */
data class SpeedRecord(
    val cellLat: String,
    val cellLon: String,
    val mcc: String,
    val mnc: String,
    val operatorName: String?,
    val rat: String,
    val rsrp: Int?,
    val downMbps: Double,
    val upMbps: Double,
    val pingMs: Int,
    val time: Long = System.currentTimeMillis()
)

/** Speed results averaged per grid cell × operator × 4G/5G. */
data class SpeedCell(
    val lat: Double,
    val lon: Double,
    val mcc: String,
    val mnc: String,
    val operatorName: String?,
    val rat: String,
    val avgDown: Double,
    val avgUp: Double,
    val avgPing: Int,
    val samples: Int
) {
    val plmn get() = "$mcc-$mnc"
}

/**
 * Speed tests are saved on the phone first, like signal measurements:
 *  - speed_all.jsonl      every test ever run on this phone (history; the map is built from it)
 *  - speed_pending.jsonl  tests not yet uploaded to the server
 */
object SpeedStore {
    private lateinit var dir: File
    private val lock = Mutex()
    private var loaded = false

    private val _cells = MutableStateFlow<Map<String, SpeedCell>>(emptyMap())
    val cells: StateFlow<Map<String, SpeedCell>> = _cells

    private val allFile get() = File(dir, "speed_all.jsonl")
    private val pendingFile get() = File(dir, "speed_pending.jsonl")

    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            dir = context.applicationContext.filesDir
            val recs = if (allFile.exists()) allFile.readLines().mapNotNull { fromJson(it) } else emptyList()
            _cells.value = aggregate(recs)
            loaded = true
        }
    }

    suspend fun add(r: SpeedRecord) = withContext(Dispatchers.IO) {
        lock.withLock {
            val line = toJson(r).toString() + "\n"
            allFile.appendText(line)
            pendingFile.appendText(line)
            _cells.value = aggregate(allFile.readLines().mapNotNull { fromJson(it) })
        }
    }

    suspend fun pending(): List<SpeedRecord> = withContext(Dispatchers.IO) {
        lock.withLock {
            if (pendingFile.exists()) pendingFile.readLines().mapNotNull { fromJson(it) } else emptyList()
        }
    }

    suspend fun dropPending(n: Int) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!pendingFile.exists()) return@withLock
            val rest = pendingFile.readLines().drop(n)
            pendingFile.writeText(rest.joinToString("") { "$it\n" })
        }
    }

    private fun aggregate(recs: List<SpeedRecord>): Map<String, SpeedCell> =
        recs.groupBy { listOf(it.cellLat, it.cellLon, it.mcc, it.mnc, it.rat) }
            .map { (_, list) ->
                val f = list.last()
                val c = SpeedCell(
                    f.cellLat.toDouble(), f.cellLon.toDouble(), f.mcc, f.mnc,
                    list.lastOrNull { it.operatorName != null }?.operatorName, f.rat,
                    list.map { it.downMbps }.average(),
                    list.map { it.upMbps }.average(),
                    list.map { it.pingMs }.average().toInt(),
                    list.size
                )
                "${c.lat}|${c.lon}|${c.plmn}|${c.rat}" to c
            }.toMap()

    private fun toJson(r: SpeedRecord) = JSONObject().apply {
        put("la", r.cellLat); put("lo", r.cellLon); put("mcc", r.mcc); put("mnc", r.mnc)
        r.operatorName?.let { put("op", it) }
        put("rat", r.rat)
        r.rsrp?.let { put("rsrp", it) }
        put("dl", r.downMbps); put("ul", r.upMbps); put("ping", r.pingMs); put("t", r.time)
    }

    private fun fromJson(line: String): SpeedRecord? = try {
        val o = JSONObject(line)
        SpeedRecord(
            o.getString("la"), o.getString("lo"), o.getString("mcc"), o.getString("mnc"),
            o.optString("op").takeIf { it.isNotBlank() }, o.getString("rat"),
            if (o.has("rsrp")) o.getInt("rsrp") else null,
            o.getDouble("dl"), o.getDouble("ul"), o.getInt("ping"), o.getLong("t")
        )
    } catch (e: Exception) {
        null
    }
}
