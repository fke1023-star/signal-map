package app.signalmap

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Live status shown in the app while recording. */
data class RecorderStatus(
    val running: Boolean = false,
    val latest: List<SignalSample> = emptyList(),
    val recorded: Int = 0,
    val uploaded: Int = 0,
    val pending: Int = 0,
    val lastError: String? = null
)

/**
 * Foreground service: while it runs, every few seconds / ~20 m it reads the signal of
 * every SIM, snaps the position to the ~100 m grid and uploads in small batches.
 */
class RecorderService : Service() {

    companion object {
        private const val CHANNEL = "recording"
        private const val NOTIF_ID = 1
        private const val ACTION_STOP = "app.signalmap.STOP"
        private const val BATCH = 20
        private const val FLUSH_MS = 30_000L

        private val _status = MutableStateFlow(RecorderStatus())
        val status: StateFlow<RecorderStatus> = _status

        /** This phone's own measurements, averaged per grid cell, so they show on the map at once. */
        private val _localCells = MutableStateFlow<Map<String, GridStat>>(emptyMap())
        val localCells: StateFlow<Map<String, GridStat>> = _localCells

        private fun addLocal(rows: List<Upload>) {
            if (rows.isEmpty()) return
            val m = _localCells.value.toMutableMap()
            for (u in rows) {
                val lat = u.cellLat.toDouble()
                val lon = u.cellLon.toDouble()
                val key = "$lat|$lon|${u.s.mcc}-${u.s.mnc}|${u.s.rat}"
                val old = m[key]
                fun avg(a: Int?, b: Int?, n: Int): Int? = when {
                    a == null -> b
                    b == null -> a
                    else -> Math.round((a.toDouble() * n + b) / (n + 1)).toInt()
                }
                m[key] = if (old == null) GridStat(
                    lat, lon, u.s.mcc, u.s.mnc, u.s.operatorName, u.s.rat,
                    u.s.rsrp, u.s.rsrq, u.s.sinr, 1
                ) else old.copy(
                    avgRsrp = avg(old.avgRsrp, u.s.rsrp, old.samples)!!,
                    avgRsrq = avg(old.avgRsrq, u.s.rsrq, old.samples),
                    avgSinr = avg(old.avgSinr, u.s.sinr, old.samples),
                    samples = old.samples + 1
                )
            }
            _localCells.value = m
        }

        fun start(ctx: Context) =
            ctx.startForegroundService(Intent(ctx, RecorderService::class.java))

        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, RecorderService::class.java).setAction(ACTION_STOP))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = mutableListOf<Upload>()
    private val lock = Mutex()
    private lateinit var reader: SignalReader
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }

    // Skip writing the same cell + same values again and again while standing still.
    private var lastKey: String? = null

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { loc -> scope.launch { onLocation(loc) } }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        reader = SignalReader(this)
        createChannel()
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            scope.launch {
                flush()
                stopSelf()
            }
            return START_NOT_STICKY
        }

        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(getString(R.string.notif_starting)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        )
        if (_status.value.running) return START_STICKY

        _status.value = RecorderStatus(running = true)
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L)
            .setMinUpdateDistanceMeters(20f)
            .setMinUpdateIntervalMillis(3_000L)
            .build()
        fused.requestLocationUpdates(req, callback, Looper.getMainLooper())

        scope.launch {
            while (isActive) {
                delay(FLUSH_MS)
                flush()
            }
        }
        return START_STICKY
    }

    private suspend fun onLocation(loc: Location) {
        if (loc.hasAccuracy() && loc.accuracy > 50f) return   // too imprecise for a 100 m grid
        val samples = reader.readAll()
        if (samples.isEmpty()) {
            _status.value = _status.value.copy(latest = emptyList())
            return
        }
        val lat = Grid.key(loc.latitude)
        val lon = Grid.key(loc.longitude)
        val key = lat + lon + samples.joinToString { "${it.mcc}${it.mnc}${it.rat}${it.rsrp}" }
        val newRows = if (key == lastKey) emptyList() else samples.map { Upload(lat, lon, it) }
        lastKey = key
        addLocal(newRows)

        val size = lock.withLock {
            queue += newRows
            queue.size
        }
        _status.value = _status.value.copy(
            latest = samples,
            recorded = _status.value.recorded + newRows.size,
            pending = size
        )
        updateNotification(samples)
        if (size >= BATCH) flush()
    }

    private suspend fun flush() {
        val batch = lock.withLock { queue.toList().also { queue.clear() } }
        if (batch.isEmpty()) return
        if (!SupabaseApi.isConfigured) {
            // Offline mode: the data stays on this phone's map only.
            _status.value = _status.value.copy(pending = 0, lastError = null)
            return
        }
        val ok = SupabaseApi.upload(batch)
        if (!ok) {
            // Keep data for the next try, but cap memory use.
            lock.withLock { queue.addAll(0, batch); while (queue.size > 2000) queue.removeAt(0) }
        }
        val pending = lock.withLock { queue.size }
        _status.value = _status.value.copy(
            uploaded = _status.value.uploaded + if (ok) batch.size else 0,
            pending = pending,
            lastError = if (ok) null else getString(R.string.err_upload)
        )
    }

    override fun onDestroy() {
        fused.removeLocationUpdates(callback)
        scope.cancel()
        _status.value = _status.value.copy(running = false)
        super.onDestroy()
    }

    // ---- notification ----

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_signal)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.stop), stop)
            .build()
    }

    private fun updateNotification(samples: List<SignalSample>) {
        val text = samples.joinToString("  ·  ") {
            "${it.operatorName ?: it.mcc + "-" + it.mnc} ${if (it.rat == "NR") "5G" else "4G"} ${it.rsrp} dBm"
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
