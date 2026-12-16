package app.signalmap

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Everything measured is saved on the phone first:
 *  - cells.json    this phone's own measurements, averaged per grid cell (what the map shows offline)
 *  - pending.jsonl raw rows not yet uploaded to the server (uploaded and removed once a server is set up)
 * Both survive closing the app and restarting the phone.
 */
object LocalStore {
    private const val MAX_PENDING = 100_000

    private lateinit var dir: File
    private val lock = Mutex()
    private var loaded = false

    private val _cells = MutableStateFlow<Map<String, GridStat>>(emptyMap())
    val cells: StateFlow<Map<String, GridStat>> = _cells

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount

    private val cellsFile get() = File(dir, "cells.json")
    private val pendingFile get() = File(dir, "pending.jsonl")

    /** Call from any entry point (activity / service). Loads saved data once. */
    fun init(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            dir = context.applicationContext.filesDir
            _cells.value = readCells()
            _pendingCount.value = if (pendingFile.exists()) pendingFile.useLines { it.count() } else 0
            loaded = true
        }
    }

    fun key(lat: Double, lon: Double, plmn: String, rat: String) = "$lat|$lon|$plmn|$rat"

    /** Saves new rows: adds them to the local averages and to the upload queue. */
    suspend fun add(rows: List<Upload>) = withContext(Dispatchers.IO) {
        if (rows.isEmpty()) return@withContext
        lock.withLock {
            val m = _cells.value.toMutableMap()
            for (u in rows) {
                val lat = u.cellLat.toDouble()
                val lon = u.cellLon.toDouble()
                val k = key(lat, lon, "${u.s.mcc}-${u.s.mnc}", u.s.rat + (u.s.mode?.let { "/$it" } ?: ""))
                val old = m[k]
                m[k] = if (old == null) GridStat(
                    lat, lon, u.s.mcc, u.s.mnc, u.s.operatorName, u.s.rat,
                    u.s.rsrp, u.s.rsrq, u.s.sinr, 1, u.s.mode
                ) else old.copy(
                    avgRsrp = avg(old.avgRsrp, u.s.rsrp, old.samples)!!,
                    avgRsrq = avg(old.avgRsrq, u.s.rsrq, old.samples),
                    avgSinr = avg(old.avgSinr, u.s.sinr, old.samples),
                    samples = old.samples + 1
                )
            }
            _cells.value = m
            writeCells(m.values)

            if (_pendingCount.value < MAX_PENDING) {
                pendingFile.appendText(rows.joinToString("") { toJson(it).toString() + "\n" })
                _pendingCount.value += rows.size
            }
        }
    }

    /** Oldest rows waiting for upload. */
    suspend fun peekPending(max: Int): List<Upload> = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!pendingFile.exists()) return@withLock emptyList()
            pendingFile.useLines { lines -> lines.take(max).mapNotNull { fromJson(it) }.toList() }
        }
    }

    /** Removes the first [n] rows after a successful upload. */
    suspend fun dropPending(n: Int) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!pendingFile.exists()) return@withLock
            val rest = pendingFile.readLines().drop(n)
            val tmp = File(dir, "pending.tmp")
            tmp.writeText(rest.joinToString("") { "$it\n" })
            tmp.renameTo(pendingFile)
            _pendingCount.value = rest.size
        }
    }

    // ---- file helpers ----

    private fun avg(a: Int?, b: Int?, n: Int): Int? = when {
        a == null -> b
        b == null -> a
        else -> Math.round((a.toDouble() * n + b) / (n + 1)).toInt()
    }

    private fun readCells(): Map<String, GridStat> {
        if (!cellsFile.exists()) return emptyMap()
        return try {
            val arr = JSONArray(cellsFile.readText())
            (0 until arr.length()).associate { i ->
                val o = arr.getJSONObject(i)
                val g = GridStat(
                    o.getDouble("lat"), o.getDouble("lon"), o.getString("mcc"), o.getString("mnc"),
                    o.optString("op").takeIf { it.isNotBlank() }, o.getString("rat"),
                    o.getInt("rsrp"),
                    if (o.has("rsrq")) o.getInt("rsrq") else null,
                    if (o.has("sinr")) o.getInt("sinr") else null,
                    o.getInt("n"),
                    o.optString("mode").takeIf { it.isNotBlank() }
                )
                key(g.lat, g.lon, g.plmn, g.rat + (g.mode?.let { "/$it" } ?: "")) to g
            }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun writeCells(cells: Collection<GridStat>) {
        val arr = JSONArray()
        cells.forEach { g ->
            arr.put(JSONObject().apply {
                put("lat", g.lat); put("lon", g.lon); put("mcc", g.mcc); put("mnc", g.mnc)
                g.operatorName?.let { put("op", it) }
                put("rat", g.rat); put("rsrp", g.avgRsrp)
                g.avgRsrq?.let { put("rsrq", it) }
                g.avgSinr?.let { put("sinr", it) }
                put("n", g.samples)
                g.mode?.let { put("mode", it) }
            })
        }
        val tmp = File(dir, "cells.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(cellsFile)
    }

    private fun toJson(u: Upload) = JSONObject().apply {
        put("la", u.cellLat); put("lo", u.cellLon)
        put("mcc", u.s.mcc); put("mnc", u.s.mnc)
        u.s.operatorName?.let { put("op", it) }
        put("rat", u.s.rat); put("rsrp", u.s.rsrp)
        u.s.rsrq?.let { put("rsrq", it) }
        u.s.sinr?.let { put("sinr", it) }
        u.s.mode?.let { put("mode", it) }
        put("t", System.currentTimeMillis())
    }

    private fun fromJson(line: String): Upload? = try {
        val o = JSONObject(line)
        Upload(
            o.getString("la"), o.getString("lo"),
            SignalSample(
                o.getString("mcc"), o.getString("mnc"),
                o.optString("op").takeIf { it.isNotBlank() }, o.getString("rat"),
                o.getInt("rsrp"),
                if (o.has("rsrq")) o.getInt("rsrq") else null,
                if (o.has("sinr")) o.getInt("sinr") else null,
                o.optString("mode").takeIf { it.isNotBlank() }
            )
        )
    } catch (e: Exception) {
        null
    }
}
