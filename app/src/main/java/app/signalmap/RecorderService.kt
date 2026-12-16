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
    val waitingGps: Boolean = false,
    val mode: String? = null,
    val probeOk: Int = 0,
    val probeFail: Int = 0,
    val lastProbeMs: Int? = null,
    val lastProbeError: String? = null,
    val events: Int = 0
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

    private lateinit var monitor: NetworkMonitor
    @Volatile private var lastSamples: List<SignalSample> = emptyList()
    private var noServiceSince: Long? = null
    private var lastProbeAt = 0L
    private var fallbackJob: kotlinx.coroutines.Job? = null

    private fun rank(m: String?) = when (m) {
        Mode.SA -> 3; Mode.NSA -> 2; Mode.LTE -> 1; Mode.LEGACY -> 0; else -> -1
    }

    /** Builds an event at the current place (if GPS is recent) for the data SIM's operator. */
    private fun event(type: String, from: String? = null, to: String? = null,
                      dur: Int? = null, detail: String? = null): NetEvent {
        val loc = lastFix?.takeIf { System.currentTimeMillis() - it.time < 120_000 }
        val s = lastSamples.firstOrNull()
        return NetEvent(
            type, loc?.let { Grid.key(it.latitude) }, loc?.let { Grid.key(it.longitude) },
            s?.mcc, s?.mnc, s?.operatorName, from, to, s?.rsrp, dur, detail
        )
    }

    private fun save(e: NetEvent) = scope.launch {
        EventStore.add(e)
        _status.value = _status.value.copy(events = _status.value.events + 1)
    }

    private val monitorListener = object : NetworkMonitor.Listener {
        override fun onModeChanged(from: String, to: String) {
            _status.value = _status.value.copy(mode = to)
            if (to == Mode.NONE || from == Mode.NONE) return       // handled as no-service
            if (rank(to) < rank(from)) {
                // Count it only if it lasts 10 s (filters idle-mode EN-DC flicker).
                fallbackJob?.cancel()
                fallbackJob = scope.launch {
                    delay(10_000)
                    if (rank(monitor.mode) < rank(from) && monitor.mode != Mode.NONE) {
                        save(event(EventType.FALLBACK, from, monitor.mode))
                    }
                }
            }
        }

        override fun onServiceChanged(inService: Boolean) {
            if (!inService) {
                if (noServiceSince == null) noServiceSince = System.currentTimeMillis()
            } else {
                noServiceSince?.let { since ->
                    val dur = ((System.currentTimeMillis() - since) / 1000).toInt()
                    if (dur >= 3) save(event(EventType.NO_SERVICE, dur = dur))
                }
                noServiceSince = null
            }
        }

        override fun onPduChanged(info: PduInfo) {
            scope.launch {
                val eg = monitor.egress()
                val detail = buildString {
                    append(info.signature)
                    append(" | ipv4=").append(info.ipv4.joinToString(","))
                    append(" | ipv6=").append(if (info.ipv6.isEmpty()) "none" else "yes")
                    append(" | cgnat=").append(info.cgnat)
                    eg?.let { append(" | egress=${it.ip} ${it.org ?: ""} ${it.city ?: ""} ${it.country ?: ""}") }
                }
                val lastSig = EventStore.events.value.lastOrNull { it.type == EventType.PDU_CHANGE }
                    ?.detail?.substringBefore(" | ")
                if (lastSig != info.signature) save(event(EventType.PDU_CHANGE, detail = detail))
            }
        }
    }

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
        EventStore.init(this)
        monitor = NetworkMonitor(this)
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
        monitor.start(monitorListener)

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
        monitor.updateMode()
        val mode = monitor.mode
        // Tag 5G readings with SA / NSA so the map can show SA coverage on its own.
        val samples = reader.readAll().map {
            if (it.rat == "NR") it.copy(mode = if (mode == Mode.SA) Mode.SA else Mode.NSA) else it
        }
        lastSamples = samples
        _status.value = _status.value.copy(mode = mode)
        maybeProbe(periodMs, samples)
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

    /**
     * Data availability probe over mobile data, at most every 10 s. A failure while the radio
     * looks fine (in service, RSRP >= -110 dBm) is logged: that points at core network / transport.
     */
    private suspend fun maybeProbe(periodMs: Long, samples: List<SignalSample>) {
        val now = System.currentTimeMillis()
        if (now - lastProbeAt < maxOf(periodMs, 10_000L) - 500) return
        lastProbeAt = now
        if (monitor.network == null) {
            _status.value = _status.value.copy(lastProbeMs = null, lastProbeError = "no mobile data")
            return   // mobile data off or not attached: not counted as a failure
        }
        val r = monitor.probe()
        val best = samples.maxOfOrNull { it.rsrp }
        _status.value = _status.value.copy(
            probeOk = _status.value.probeOk + if (r.ok) 1 else 0,
            probeFail = _status.value.probeFail + if (r.ok) 0 else 1,
            lastProbeMs = if (r.ok) r.ms else null,
            lastProbeError = r.error
        )
        if (!r.ok && monitor.inService && best != null && best >= -110) {
            save(event(EventType.DATA_FAIL, detail = r.error))
        }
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
            val ev = EventStore.pending()
            if (ev.isNotEmpty() && SupabaseApi.uploadEvents(ev)) EventStore.dropPending(ev.size)
        } finally {
            uploadLock.unlock()
        }
    }

    override fun onDestroy() {
        noServiceSince?.let { since ->
            val dur = ((System.currentTimeMillis() - since) / 1000).toInt()
            if (dur >= 3) kotlinx.coroutines.runBlocking { EventStore.add(event(EventType.NO_SERVICE, dur = dur)) }
        }
        monitor.stop()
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
