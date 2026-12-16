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
    val lastError: String? = null,
    val waitingGps: Boolean = false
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

        fun start(ctx: Context) =
            ctx.startForegroundService(Intent(ctx, RecorderService::class.java))

        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, RecorderService::class.java).setAction(ACTION_STOP))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val uploadLock = Mutex()
    private lateinit var reader: SignalReader
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }

    // Newest GPS fix; the measurement timer uses it on every tick.
    @Volatile private var lastFix: Location? = null
    private var locIntervalMs = 0L

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { lastFix = it }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        reader = SignalReader(this)
        LocalStore.init(this)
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

        // Measure on a fixed timer: every period, take the newest GPS fix and the signal, save it.
        scope.launch {
            while (isActive) {
                val periodMs = Settings.periodSec(this@RecorderService) * 1000L
                ensureLocationUpdates(periodMs)
                measureOnce(periodMs)
                delay(periodMs)
            }
        }
        scope.launch {
            while (isActive) {
                delay(FLUSH_MS)
                flush()
            }
        }
        return START_STICKY
    }

    /** GPS update rate follows the measurement period (2 s ... 30 s) to save battery on long periods. */
    @SuppressLint("MissingPermission")
    private fun ensureLocationUpdates(periodMs: Long) {
        val wanted = periodMs.coerceIn(2_000L, 30_000L)
        if (wanted == locIntervalMs) return
        locIntervalMs = wanted
        fused.removeLocationUpdates(callback)
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, wanted)
            .setMinUpdateIntervalMillis(1_000L)
            .build()
        fused.requestLocationUpdates(req, callback, Looper.getMainLooper())
    }

    private suspend fun measureOnce(periodMs: Long) {
        val samples = reader.readAll()
        val loc = lastFix
        val maxAge = maxOf(periodMs * 2, 30_000L)
        val fresh = loc != null &&
                (System.currentTimeMillis() - loc.time) <= maxAge &&
                (!loc.hasAccuracy() || loc.accuracy <= 50f)   // too imprecise for a 100 m grid
        if (!fresh) {
            _status.value = _status.value.copy(latest = samples, waitingGps = true)
            return
        }
        if (samples.isEmpty()) {
            _status.value = _status.value.copy(latest = emptyList(), waitingGps = false)
            return
        }
        val lat = Grid.key(loc!!.latitude)
        val lon = Grid.key(loc.longitude)
        val newRows = samples.map { Upload(lat, lon, it) }
        LocalStore.add(newRows)   // saved on the phone first

        val pending = LocalStore.pendingCount.value
        _status.value = _status.value.copy(
            latest = samples,
            recorded = _status.value.recorded + newRows.size,
            pending = pending,
            waitingGps = false
        )
        updateNotification(samples)
        if (pending >= BATCH) flush()
    }

    /** Uploads saved rows (oldest first) and removes them from the phone's queue once stored. */
    private suspend fun flush() {
        if (!SupabaseApi.isConfigured) return          // offline mode: everything stays on the phone
        if (!uploadLock.tryLock()) return
        try {
            while (true) {
                val batch = LocalStore.peekPending(500)
                if (batch.isEmpty()) break
                val ok = SupabaseApi.upload(batch)
                if (!ok) {
                    _status.value = _status.value.copy(lastError = getString(R.string.err_upload))
                    break
                }
                LocalStore.dropPending(batch.size)
                _status.value = _status.value.copy(
                    uploaded = _status.value.uploaded + batch.size,
                    pending = LocalStore.pendingCount.value,
                    lastError = null
                )
            }
        } finally {
            uploadLock.unlock()
        }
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
