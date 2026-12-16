package app.signalmap

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Service-test history, saved on the phone (service_tests.jsonl). */
object ServiceStore {
    private val lock = Mutex()
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "service_tests.jsonl")

    suspend fun add(
        ctx: Context, r: ServiceResult, cellLat: String?, cellLon: String?,
        plmn: String?, operatorName: String?, mode: String?, rsrp: Int?
    ) = withContext(Dispatchers.IO) {
        val o = JSONObject().apply {
            put("t", System.currentTimeMillis()); put("test", r.test); put("ok", r.ok)
            r.error?.let { put("error", it) }
            r.dnsMs?.let { put("dns", it) }; r.connectMs?.let { put("connect", it) }
            r.tlsMs?.let { put("tls", it) }; r.ttfbMs?.let { put("ttfb", it) }
            r.totalMs?.let { put("total", it) }; r.bytes?.let { put("bytes", it) }
            r.mbps?.let { put("mbps", it) }; r.protocol?.let { put("proto", it) }
            r.detail?.let { put("detail", it) }
            cellLat?.let { put("la", it) }; cellLon?.let { put("lo", it) }
            plmn?.let { put("plmn", it) }; operatorName?.let { put("op", it) }
            mode?.let { put("mode", it) }; rsrp?.let { put("rsrp", it) }
        }
        lock.withLock { file(ctx).appendText(o.toString() + "\n") }
    }

    /** Last [n] results as readable lines, newest first. */
    suspend fun recent(ctx: Context, n: Int): List<String> = withContext(Dispatchers.IO) {
        val f = file(ctx)
        if (!f.exists()) return@withContext emptyList()
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        f.readLines().takeLast(n).reversed().mapNotNull { line ->
            try {
                val o = JSONObject(line)
                buildString {
                    append(fmt.format(Date(o.getLong("t")))).append("  ")
                    append(o.optString("op", o.optString("plmn", ""))).append(" ")
                    append(o.optString("mode", "")).append("  ")
                    append(o.getString("test")).append(": ")
                    append(if (o.getBoolean("ok")) "OK" else "FAIL ${o.optString("error")}")
                    if (o.has("mbps")) append(String.format(Locale.US, " · %.1f Mbps", o.getDouble("mbps")))
                    if (o.has("total")) append(" · ${o.getInt("total")} ms")
                }
            } catch (e: Exception) { null }
        }
    }

    /** Full history file, for sharing / export. */
    fun exportFile(ctx: Context): File = file(ctx)
}
