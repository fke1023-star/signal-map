package app.signalmap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

/** One aggregated grid cell, as returned by the grid_stats view. */
data class GridStat(
    val lat: Double,
    val lon: Double,
    val mcc: String,
    val mnc: String,
    val operatorName: String?,
    val rat: String,
    val avgRsrp: Int,
    val avgRsrq: Int?,
    val avgSinr: Int?,
    val samples: Int
) {
    val plmn get() = "$mcc-$mnc"
}

/** Measurement ready to upload (already snapped to the grid). */
data class Upload(val cellLat: String, val cellLon: String, val s: SignalSample)

/** Minimal Supabase REST (PostgREST) client. */
object SupabaseApi {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val JSON = "application/json".toMediaType()

    val isConfigured get() = BuildConfig.SUPABASE_URL.startsWith("https://") &&
            BuildConfig.SUPABASE_ANON_KEY.isNotBlank()

    private fun base() = BuildConfig.SUPABASE_URL.trimEnd('/') + "/rest/v1"

    private fun Request.Builder.auth() = this
        .header("apikey", BuildConfig.SUPABASE_ANON_KEY)
        .header("Authorization", "Bearer ${BuildConfig.SUPABASE_ANON_KEY}")

    /** Returns true if the batch was stored. */
    suspend fun upload(batch: List<Upload>): Boolean = withContext(Dispatchers.IO) {
        if (batch.isEmpty() || !isConfigured) return@withContext false
        val arr = JSONArray()
        batch.forEach { u ->
            arr.put(JSONObject().apply {
                put("cell_lat", u.cellLat)
                put("cell_lon", u.cellLon)
                put("mcc", u.s.mcc)
                put("mnc", u.s.mnc)
                put("operator_name", u.s.operatorName?.take(40) ?: JSONObject.NULL)
                put("rat", u.s.rat)
                put("rsrp", u.s.rsrp)
                put("rsrq", u.s.rsrq ?: JSONObject.NULL)
                put("sinr", u.s.sinr ?: JSONObject.NULL)
            })
        }
        val req = Request.Builder()
            .url(base() + "/measurements")
            .auth()
            .header("Prefer", "return=minimal")
            .post(arr.toString().toRequestBody(JSON))
            .build()
        try {
            http.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }

    /** Loads aggregated cells inside a bounding box. */
    suspend fun loadGrid(south: Double, west: Double, north: Double, east: Double): List<GridStat> =
        withContext(Dispatchers.IO) {
            if (!isConfigured) return@withContext emptyList()
            fun f(v: Double) = String.format(Locale.US, "%.3f", v)
            val url = base() + "/grid_stats?select=*" +
                    "&cell_lat=gte.${f(Grid.snap(south))}&cell_lat=lte.${f(north)}" +
                    "&cell_lon=gte.${f(Grid.snap(west))}&cell_lon=lte.${f(east)}" +
                    "&limit=20000"
            val req = Request.Builder().url(url).auth().get().build()
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val arr = JSONArray(resp.body?.string() ?: "[]")
                    (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        GridStat(
                            lat = o.getDouble("cell_lat"),
                            lon = o.getDouble("cell_lon"),
                            mcc = o.getString("mcc"),
                            mnc = o.getString("mnc"),
                            operatorName = o.optString("operator_name").takeIf { it.isNotBlank() && it != "null" },
                            rat = o.getString("rat"),
                            avgRsrp = o.getInt("avg_rsrp"),
                            avgRsrq = if (o.isNull("avg_rsrq")) null else o.getInt("avg_rsrq"),
                            avgSinr = if (o.isNull("avg_sinr")) null else o.getInt("avg_sinr"),
                            samples = o.getInt("samples")
                        )
                    }
                }
            } catch (e: Exception) {
                emptyList()
            }
        }

    suspend fun uploadSpeed(list: List<SpeedRecord>): Boolean = withContext(Dispatchers.IO) {
        if (list.isEmpty() || !isConfigured) return@withContext false
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(JSONObject().apply {
                put("cell_lat", r.cellLat); put("cell_lon", r.cellLon)
                put("mcc", r.mcc); put("mnc", r.mnc)
                put("operator_name", r.operatorName?.take(40) ?: JSONObject.NULL)
                put("rat", r.rat)
                put("rsrp", r.rsrp ?: JSONObject.NULL)
                put("down_mbps", r.downMbps); put("up_mbps", r.upMbps); put("ping_ms", r.pingMs)
            })
        }
        val req = Request.Builder().url(base() + "/speed_tests").auth()
            .header("Prefer", "return=minimal")
            .post(arr.toString().toRequestBody(JSON)).build()
        try { http.newCall(req).execute().use { it.isSuccessful } } catch (e: Exception) { false }
    }

    suspend fun loadSpeedGrid(south: Double, west: Double, north: Double, east: Double): List<SpeedCell> =
        withContext(Dispatchers.IO) {
            if (!isConfigured) return@withContext emptyList()
            fun f(v: Double) = String.format(Locale.US, "%.3f", v)
            val url = base() + "/speed_stats?select=*" +
                    "&cell_lat=gte.${f(Grid.snap(south))}&cell_lat=lte.${f(north)}" +
                    "&cell_lon=gte.${f(Grid.snap(west))}&cell_lon=lte.${f(east)}&limit=20000"
            try {
                http.newCall(Request.Builder().url(url).auth().get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val arr = JSONArray(resp.body?.string() ?: "[]")
                    (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        SpeedCell(
                            o.getDouble("cell_lat"), o.getDouble("cell_lon"),
                            o.getString("mcc"), o.getString("mnc"),
                            o.optString("operator_name").takeIf { it.isNotBlank() && it != "null" },
                            o.getString("rat"), o.getDouble("avg_down"), o.getDouble("avg_up"),
                            o.getInt("avg_ping"), o.getInt("samples")
                        )
                    }
                }
            } catch (e: Exception) {
                emptyList()
            }
        }
}
