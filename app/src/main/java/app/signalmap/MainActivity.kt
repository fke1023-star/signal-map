package app.signalmap

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.signalmap.databinding.ActivityMainBinding
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import android.location.Location
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon
import android.graphics.drawable.GradientDrawable
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val map: MapView get() = b.map
    private var myLocation: MyLocationNewOverlay? = null

    /** Cells from the shared server, keyed by "lat|lon|plmn|rat". */
    private val serverCells = HashMap<String, GridStat>()
    private val serverSpeed = HashMap<String, SpeedCell>()
    private var serverEvents: List<NetEvent> = emptyList()
    private var unsentEvents: List<NetEvent> = emptyList()
    private val markers = mutableListOf<Marker>()
    private var showEvents = true
    private val polygons = mutableListOf<Polygon>()

    private var operators: List<Pair<String, String>> = emptyList()   // plmn -> label
    private var selectedPlmn: String? = null
    private var ratFilter: String? = null          // null = best of 4G/5G
    private var metric = Metric.COVERAGE
    private var loadJob: Job? = null
    private var pendingStart = false
    private var lastUploaded = 0
    private var centredOnUser = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            enableMyLocation()
            if (pendingStart) startRecording()
        } else if (pendingStart) {
            Snackbar.make(b.root, R.string.need_location, Snackbar.LENGTH_LONG).show()
        }
        pendingStart = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // osmdroid needs a user agent (OpenStreetMap tile usage policy) and a cache location.
        Configuration.getInstance().load(this, getSharedPreferences("osmdroid", MODE_PRIVATE))
        Configuration.getInstance().userAgentValue = "$packageName/${BuildConfig.VERSION_NAME}"

        LocalStore.init(this)
        SpeedStore.init(this)
        EventStore.init(this)
        Timeline.init(this)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        if (!SupabaseApi.isConfigured) b.configWarning.visibility = View.VISIBLE

        setupMap()
        setupControls()
        buildLegend()

        b.recordButton.setOnClickListener {
            if (RecorderService.status.value.running) RecorderService.stop(this)
            else startRecording()
        }
        updatePeriodButton()
        b.periodButton.setOnClickListener { showPeriodDialog() }
        b.speedButton.setOnClickListener { v ->
            android.widget.PopupMenu(this, v).apply {
                menu.add(0, 1, 0, R.string.speed_title)
                menu.add(0, 2, 1, R.string.svc_title)
                menu.add(0, 7, 1, R.string.it_volte_title)
                menu.add(0, 5, 2, R.string.it_title)
                menu.add(0, 3, 3, R.string.svc_servers)
                menu.add(0, 4, 4, R.string.svc_history)
                menu.add(0, 6, 5, R.string.it_eng_menu)
                setOnMenuItemClickListener {
                    when (it.itemId) {
                        1 -> confirmSpeedTest()
                        2 -> confirmServiceTests()
                        3 -> editServers()
                        4 -> showHistory()
                        5 -> chooseInterop()
                        6 -> openEngineeringMenu()
                        7 -> if (hasLocation()) runInterop(Scenario.VOLTE, 1, 0) else
                            permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_PHONE_STATE))
                    }
                    true
                }
            }.show()
        }

        // Optional: start measuring as soon as the app opens.
        if (savedInstanceState == null && Settings.autoStart(this) && !RecorderService.status.value.running) {
            startRecording()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { RecorderService.status.collect { renderStatus(it) } }
                launch { EventStore.events.collect { redraw() } }
                launch {
                    SpeedStore.cells.collect {
                        refreshOperators()
                        redraw()
                    }
                }
                launch {
                    LocalStore.cells.collect {
                        refreshOperators()
                        redraw()
                    }
                }
            }
        }
    }

    // ---------------- quick network info card ----------------

    private var infoMonitor: NetworkMonitor? = null
    private var infoJob: Job? = null
    private var infoExpanded = true
    private var infoProbe: String = "–"
    private var infoLastProbe = 0L
    private var infoSample: SignalSample? = null

    private fun startInfo() {
        if (infoJob?.isActive == true) return
        val m = NetworkMonitor(this).also { it.start(null) }
        infoMonitor = m
        infoJob = lifecycleScope.launch {
            val reader = SignalReader(this@MainActivity)
            while (true) {
                m.pollServiceState(); m.updateMode()
                val st = RecorderService.status.value
                val samples = if (st.running && st.latest.isNotEmpty()) st.latest else reader.readAll()
                val plmn = dataPlmn()
                val s = samples.filter { "${it.mcc}-${it.mnc}" == plmn || plmn == null }
                    .let { l -> l.firstOrNull { it.rat == "NR" } ?: l.firstOrNull() }
                // Probe: use the recorder's when it runs, else our own every 15 s.
                if (st.running && st.lastProbeMs != null) infoProbe = "${st.lastProbeMs} ms"
                else if (System.currentTimeMillis() - infoLastProbe > 15_000 && m.network != null) {
                    infoLastProbe = System.currentTimeMillis()
                    val r = m.probe()
                    infoProbe = if (r.ok) "${r.ms} ms" else getString(R.string.info_probe_fail)
                } else if (m.network == null) infoProbe = getString(R.string.info_no_data)
                infoSample = s
                renderInfo(m, s)
                delay(3_000)
            }
        }
    }

    private fun stopInfo() {
        infoJob?.cancel(); infoJob = null
        infoMonitor?.stop(); infoMonitor = null
    }

    private fun shortReg(r: RegState?) = when (r?.state) {
        null -> "–"
        "registered" -> getString(R.string.reg_registered)
        "registered-roaming" -> getString(R.string.reg_roaming)
        "searching" -> getString(R.string.reg_searching)
        else -> getString(R.string.reg_denied)
    }

    private fun renderInfo(m: NetworkMonitor, s: SignalSample?) {
        val op = s?.operatorName ?: s?.let { "${it.mcc}-${it.mnc}" } ?: "–"
        b.infoHead.text = getString(R.string.info_head, op, modeLabel(m.mode), if (infoExpanded) "▾" else "▸")
        if (!infoExpanded) { b.infoBody.visibility = View.GONE; return }
        b.infoBody.visibility = View.VISIBLE
        val pdu = m.pdu()
        b.infoBody.text = buildString {
            append("PS ").append(shortReg(m.ps)).append(" · CS ").append(shortReg(m.cs)).append("\n")
            s?.let {
                append("RSRP ${it.rsrp}")
                it.rsrq?.let { v -> append(" · RSRQ $v") }
                it.sinr?.let { v -> append(" · SINR $v") }
                append("\n")
            }
            m.cell?.let { append(it.desc).append("\n") }
            append(pdu?.let { "${it.stack} · MTU ${if (it.mtu > 0) it.mtu else "–"}" } ?: "PDU –")
            append(" · ").append(getString(R.string.info_probe)).append(" ").append(infoProbe)
            ClockSync.last.value?.let { append("\n").append(getString(R.string.info_clock, it.offsetMs)) }
        }
    }

    override fun onStart() {
        super.onStart()
        startInfo()
    }

    override fun onStop() {
        stopInfo()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
        myLocation?.enableMyLocation()
    }

    override fun onPause() {
        myLocation?.disableMyLocation()
        map.onPause()
        super.onPause()
    }

    // ---------------- map ----------------

    private fun setupMap() {
        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        map.isTilesScaledToDpi = true
        map.minZoomLevel = 4.0
        map.maxZoomLevel = 19.0
        // Start over Belgrade until we know where the user is.
        map.controller.setZoom(14.0)
        map.controller.setCenter(GeoPoint(44.8125, 20.4612))

        map.addMapListener(object : MapListener {
            override fun onScroll(event: ScrollEvent?): Boolean { scheduleLoad(); return false }
            override fun onZoom(event: ZoomEvent?): Boolean { scheduleLoad(); return false }
        })

        if (hasLocation()) enableMyLocation()
        else permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
        scheduleLoad()
    }

    @SuppressLint("MissingPermission")
    private fun enableMyLocation() {
        if (!hasLocation() || myLocation != null) return
        val overlay = MyLocationNewOverlay(GpsMyLocationProvider(this), map)
        overlay.enableMyLocation()
        map.overlays.add(overlay)
        myLocation = overlay

        LocationServices.getFusedLocationProviderClient(this).lastLocation.addOnSuccessListener { loc ->
            if (loc != null && !centredOnUser) {
                centredOnUser = true
                map.controller.animateTo(GeoPoint(loc.latitude, loc.longitude), 16.0, 800L)
            }
        }
    }

    private fun scheduleLoad() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            delay(400)
            if (map.zoomLevelDouble < 13.0) {
                b.zoomHint.visibility = View.VISIBLE
                clearPolygons()
                b.emptyHint.visibility = View.GONE
                map.invalidate()
                return@launch
            }
            b.zoomHint.visibility = View.GONE
            redraw()   // local data right away
            val bb = map.boundingBox
            val rows = SupabaseApi.loadGrid(bb.latSouth, bb.lonWest, bb.latNorth, bb.lonEast)
            rows.forEach { serverCells[LocalStore.key(it.lat, it.lon, it.plmn, it.rat + (it.mode?.let { m -> "/$m" } ?: ""))] = it }
            if (SupabaseApi.isConfigured) {
                serverEvents = SupabaseApi.loadEvents(bb.latSouth, bb.lonWest, bb.latNorth, bb.lonEast)
                unsentEvents = EventStore.pending()
            }
            SupabaseApi.loadSpeedGrid(bb.latSouth, bb.lonWest, bb.latNorth, bb.lonEast)
                .forEach { serverSpeed["${it.lat}|${it.lon}|${it.plmn}|${it.rat}"] = it }
            refreshOperators()
            redraw()
        }
    }

    private fun clearPolygons() {
        map.overlays.removeAll(polygons.toSet())
        polygons.clear()
        map.overlays.removeAll(markers.toSet())
        markers.clear()
    }

    private fun ratMatches(rat: String, mode: String?): Boolean = when (ratFilter) {
        null -> true
        "SA" -> rat == "NR" && (mode == null || mode == Mode.SA)
        else -> rat == ratFilter
    }

    /** Event markers: no service, 5G fallback, data failure with good signal. */
    private fun drawEvents(plmn: String) {
        if (!showEvents) return
        val bb = map.boundingBox
        val src = if (SupabaseApi.isConfigured) serverEvents + unsentEvents else EventStore.events.value
        val groups = src
            .filter { it.type != EventType.PDU_CHANGE && it.cellLat != null && it.cellLon != null }
            .filter { it.plmn == null || it.plmn == plmn }
            .groupBy { Triple(it.cellLat, it.cellLon, it.type) }
        val dp = resources.displayMetrics.density
        for ((k, list) in groups) {
            val lat = k.first!!.toDouble(); val lon = k.second!!.toDouble()
            if (lat > bb.latNorth || lat + Grid.STEP < bb.latSouth || lon > bb.lonEast || lon + Grid.STEP < bb.lonWest) continue
            // Each type at its own spot inside the square, so they don't hide each other.
            val (dx, color) = when (k.third) {
                EventType.NO_SERVICE -> 0.25 to Color.rgb(0x20, 0x20, 0x20)
                EventType.FALLBACK -> 0.5 to Color.rgb(0x7B, 0x3F, 0xE4)
                else -> 0.75 to Color.rgb(0x15, 0x65, 0xC0)
            }
            val m = Marker(map).apply {
                position = GeoPoint(lat + Grid.STEP * 0.5, lon + Grid.STEP * dx)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                icon = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    setStroke((2 * dp).toInt(), Color.WHITE)
                    val size = ((if (list.size > 1) 16 else 12) * dp).toInt()
                    setSize(size, size)
                }
                infoWindow = null
                setOnMarkerClickListener { _, _ -> showEventInfo(k.third, list); true }
            }
            map.overlays.add(m)
            markers += m
        }
    }

    private fun modeLabel(m: String?) = when (m) {
        Mode.SA -> "5G SA"; Mode.NSA -> "5G NSA"; Mode.LTE -> "4G"; Mode.LEGACY -> "2G/3G"
        Mode.NONE -> getString(R.string.mode_none); else -> m ?: "–"
    }

    private fun showEventInfo(type: String, list: List<NetEvent>) {
        val msg = when (type) {
            EventType.NO_SERVICE -> getString(R.string.ev_no_service_info, list.size,
                list.mapNotNull { it.durationSec }.maxOrNull() ?: 0)
            EventType.FALLBACK -> getString(R.string.ev_fallback_info, list.size,
                list.groupingBy { "${modeLabel(it.fromMode)}→${modeLabel(it.toMode)}" }.eachCount()
                    .entries.joinToString(", ") { "${it.key} ×${it.value}" })
            else -> getString(R.string.ev_data_fail_info, list.size,
                list.mapNotNull { it.rsrp }.maxOrNull()?.toString() ?: "–")
        }
        Snackbar.make(b.root, msg, Snackbar.LENGTH_LONG).setAnchorView(b.bottomPanel).show()
    }

    /** Server data, with this phone's own cells filling the gaps (or everything, when offline). */
    private fun allCells(): Collection<GridStat> {
        val merged = HashMap<String, GridStat>(LocalStore.cells.value)
        merged.putAll(serverCells)
        return merged.values
    }

    private fun allSpeedCells(): Collection<SpeedCell> {
        val merged = HashMap<String, SpeedCell>(SpeedStore.cells.value)
        merged.putAll(serverSpeed)
        return merged.values
    }

    private fun addSquare(lat: Double, lon: Double, color: Int, onClick: () -> Unit) {
        val d = Grid.STEP
        val p = Polygon(map).apply {
            points = listOf(
                GeoPoint(lat, lon), GeoPoint(lat + d, lon),
                GeoPoint(lat + d, lon + d), GeoPoint(lat, lon + d), GeoPoint(lat, lon)
            )
            fillPaint.color = SignalColors.withAlpha(color, 150)
            outlinePaint.color = SignalColors.withAlpha(Color.WHITE, 110)
            outlinePaint.strokeWidth = 1.5f
            infoWindow = null
            setOnClickListener { _, _, _ -> onClick(); true }
        }
        map.overlays.add(0, p)   // below the my-location dot
        polygons += p
    }

    private fun redraw() {
        clearPolygons()
        val plmn = selectedPlmn
        if (plmn == null || map.zoomLevelDouble < 13.0) { map.invalidate(); updateEmptyHint(0); return }
        val bb = map.boundingBox

        if (metric == Metric.SPEED) {
            val shown = allSpeedCells()
                .filter { it.plmn == plmn && ratMatches(it.rat, null) }
                .filter {
                    it.lat + Grid.STEP >= bb.latSouth && it.lat <= bb.latNorth &&
                            it.lon + Grid.STEP >= bb.lonWest && it.lon <= bb.lonEast
                }
                .groupBy { it.lat to it.lon }
                .map { (_, list) -> list.maxBy { it.avgDown } }
            shown.forEach { s -> addSquare(s.lat, s.lon, SignalColors.speedColor(s.avgDown)) { showSpeedInfo(s) } }
            drawEvents(plmn)
            map.invalidate()
            updateEmptyHint(shown.size)
            return
        }

        val shown = allCells()
            .filter { it.plmn == plmn && ratMatches(it.rat, it.mode) }
            .filter {
                it.lat + Grid.STEP >= bb.latSouth && it.lat <= bb.latNorth &&
                        it.lon + Grid.STEP >= bb.lonWest && it.lon <= bb.lonEast
            }
            // "4G + 5G": keep the stronger one per cell
            .groupBy { it.lat to it.lon }
            .map { (_, list) -> list.maxBy { it.avgRsrp } }

        for (s in shown) {
            val color = SignalColors.colorFor(s, metric) ?: continue
            addSquare(s.lat, s.lon, color) { showCellInfo(s) }
        }
        drawEvents(plmn)
        map.invalidate()
        updateEmptyHint(shown.size)
    }

    private fun updateEmptyHint(count: Int) {
        b.emptyHint.visibility =
            if (count == 0 && b.zoomHint.visibility != View.VISIBLE) View.VISIBLE else View.GONE
    }

    private fun showCellInfo(s: GridStat) {
        val tech = if (s.rat == "NR") "5G" else "4G"
        val msg = getString(
            R.string.cell_info,
            s.operatorName ?: s.plmn, tech, s.avgRsrp,
            s.avgRsrq?.toString() ?: "–", s.avgSinr?.toString() ?: "–", s.samples
        )
        Snackbar.make(b.root, msg, Snackbar.LENGTH_LONG).setAnchorView(b.bottomPanel).show()
    }

    private fun showSpeedInfo(s: SpeedCell) {
        val tech = if (s.rat == "NR") "5G" else "4G"
        val msg = getString(R.string.speed_cell_info, s.operatorName ?: s.plmn, tech, s.avgDown, s.avgUp, s.avgPing, s.samples)
        Snackbar.make(b.root, msg, Snackbar.LENGTH_LONG).setAnchorView(b.bottomPanel).show()
    }

    // ---------------- controls ----------------

    private fun setupControls() {
        b.ratGroup.check(R.id.ratAll)
        b.ratGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            ratFilter = when (id) { R.id.rat4g -> "LTE"; R.id.rat5g -> "NR"; R.id.ratSa -> "SA"; else -> null }
            redraw()
        }
        b.showEvents.isChecked = showEvents
        b.showEvents.setOnCheckedChangeListener { _, on -> showEvents = on; redraw() }
        b.detailsButton.setOnClickListener { v ->
            android.widget.PopupMenu(this, v).apply {
                menu.add(0, 1, 0, R.string.timeline_title)
                menu.add(0, 3, 2, R.string.mark_title)
                menu.add(0, 4, 3, R.string.export_session)
                menu.add(0, 5, 4, R.string.export_day)
                menu.add(0, 6, 5, R.string.clock_sync)
                setOnMenuItemClickListener {
                    when (it.itemId) {
                        1 -> showTimeline()
                        2 -> showDetails()
                        3 -> showMarkDialog()
                        4 -> exportReport(sessionOnly = true)
                        5 -> exportReport(sessionOnly = false)
                        6 -> syncClock()
                    }
                    true
                }
            }.show()
        }
        b.markButton.setOnClickListener { showMarkDialog() }
        b.infoHead.setOnClickListener {
            infoExpanded = !infoExpanded
            infoMonitor?.let { m -> renderInfo(m, infoSample) }
        }
        b.infoBody.setOnClickListener { showDetails() }
        b.infoCard.setOnClickListener { showDetails() }
        b.metricGroup.check(R.id.metricCoverage)
        b.metricGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            metric = when (id) {
                R.id.metricQuality -> Metric.QUALITY
                R.id.metricSpeed -> Metric.SPEED
                else -> Metric.COVERAGE
            }
            buildLegend()
            redraw()
        }
        b.operatorSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val plmn = operators.getOrNull(pos)?.first
                if (plmn != selectedPlmn) { selectedPlmn = plmn; redraw() }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    /** Operator list = this phone's SIMs + everything seen in the data. */
    private fun refreshOperators() {
        val names = LinkedHashMap<String, String>()
        RecorderService.status.value.latest.forEach {
            names["${it.mcc}-${it.mnc}"] = it.operatorName ?: "${it.mcc}-${it.mnc}"
        }
        allCells().sortedByDescending { it.samples }.forEach {
            names.putIfAbsent(it.plmn, it.operatorName ?: it.plmn)
        }
        allSpeedCells().forEach { names.putIfAbsent(it.plmn, it.operatorName ?: it.plmn) }
        val list = names.entries.map { it.key to "${it.value}  (${it.key})" }.sortedBy { it.second.lowercase() }
        if (list == operators) return
        operators = list
        b.operatorSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, list.map { it.second }
        )
        val idx = list.indexOfFirst { it.first == selectedPlmn }.takeIf { it >= 0 } ?: 0
        selectedPlmn = list.getOrNull(idx)?.first
        if (list.isNotEmpty()) b.operatorSpinner.setSelection(idx)
    }

    private fun buildLegend() {
        val labels = when (metric) {
            Metric.COVERAGE -> SignalColors.rsrpLabels
            Metric.QUALITY -> SignalColors.sinrLabels
            Metric.SPEED -> SignalColors.speedLabels
        }
        b.legendTitle.setText(when (metric) {
            Metric.COVERAGE -> R.string.legend_rsrp
            Metric.QUALITY -> R.string.legend_sinr
            Metric.SPEED -> R.string.legend_speed
        })
        b.legend.removeAllViews()
        val dp = resources.displayMetrics.density
        labels.forEachIndexed { i, text ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (2 * dp).toInt(), 0, (2 * dp).toInt())
            }
            val sw = View(this).apply {
                setBackgroundColor(SignalColors.palette[i])
                layoutParams = LinearLayout.LayoutParams((14 * dp).toInt(), (14 * dp).toInt()).apply {
                    marginEnd = (6 * dp).toInt()
                }
            }
            val tv = TextView(this).apply {
                this.text = text
                textSize = 12f
            }
            row.addView(sw); row.addView(tv)
            b.legend.addView(row)
        }
    }

    // ---------------- settings ----------------

    private fun updatePeriodButton() {
        val p = Settings.label(this, Settings.periodSec(this))
        b.periodButton.text = getString(
            if (Settings.autoStart(this)) R.string.period_button_auto else R.string.period_button, p
        )
    }

    private fun showPeriodDialog() {
        val dp = resources.displayMetrics.density
        val current = Settings.periodSec(this)
        val group = RadioGroup(this)
        Settings.PERIODS.forEachIndexed { i, sec ->
            group.addView(RadioButton(this).apply {
                id = 1000 + i
                text = Settings.label(this@MainActivity, sec)
                isChecked = sec == current
            })
        }
        val auto = CheckBox(this).apply {
            setText(R.string.auto_start)
            isChecked = Settings.autoStart(this@MainActivity)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (8 * dp).toInt(), (24 * dp).toInt(), 0)
            addView(TextView(this@MainActivity).apply { setText(R.string.period_hint); textSize = 13f })
            addView(group)
            addView(auto)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.period_title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val idx = group.checkedRadioButtonId - 1000
                Settings.PERIODS.getOrNull(idx)?.let { Settings.setPeriodSec(this, it) }
                Settings.setAutoStart(this, auto.isChecked)
                updatePeriodButton()   // a running recorder picks up the new period on its next tick
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------- interworking tests ----------------

    private fun openEngineeringMenu() {
        val candidates = listOf(
            android.content.ComponentName("com.android.settings", "com.android.settings.RadioInfo"),
            android.content.ComponentName("com.android.phone", "com.android.phone.settings.RadioInfo"),
            android.content.ComponentName("com.android.settings", "com.android.settings.TestingSettings")
        )
        for (c in candidates) {
            try { startActivity(android.content.Intent().setComponent(c)); return } catch (e: Exception) { }
        }
        // Not allowed on this phone: open the dialer with the code typed in.
        try {
            startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL,
                android.net.Uri.parse("tel:" + android.net.Uri.encode("*#*#4636#*#*"))))
        } catch (e: Exception) { }
        Snackbar.make(b.root, R.string.it_eng_hint, Snackbar.LENGTH_LONG).setAnchorView(b.bottomPanel).show()
    }

    private fun openNetworkSettings() {
        for (a in listOf(android.provider.Settings.ACTION_DATA_ROAMING_SETTINGS,
                android.provider.Settings.ACTION_NETWORK_OPERATOR_SETTINGS,
                android.provider.Settings.ACTION_WIRELESS_SETTINGS)) {
            try { startActivity(android.content.Intent(a)); return } catch (e: Exception) { }
        }
    }

    private fun chooseInterop() {
        if (!hasLocation()) {
            permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_PHONE_STATE))
            return
        }
        val names = resources.getStringArray(R.array.it_scenarios)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.it_title)
            .setItems(names) { _, i ->
                val sc = Scenario.values()[i]
                when (sc) {
                    Scenario.LEGACY_RT, Scenario.SA_RT -> {
                        val opts = intArrayOf(1, 3, 5, 10)
                        MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.it_rounds)
                            .setItems(opts.map { getString(R.string.it_rounds_n, it) }.toTypedArray()) { _, j ->
                                runInterop(sc, opts[j], 0)
                            }.show()
                    }
                    Scenario.SR -> {
                        val opts = listOf(3 to 15, 5 to 20, 5 to 40)
                        MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.it_rounds)
                            .setItems(opts.map { getString(R.string.it_sr_opt, it.first, it.second) }.toTypedArray()) { _, j ->
                                runInterop(sc, opts[j].first, opts[j].second)
                            }.show()
                    }
                    else -> runInterop(sc, 1, 0)
                }
            }
            .show()
    }

    private fun runInterop(sc: Scenario, rounds: Int, idle: Int) {
        val dp = resources.displayMetrics.density
        val runner = InteropRunner(this, lifecycleScope)
        val instr = TextView(this).apply { textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        val status = TextView(this).apply { textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE }
        val graph = LatencyGraph(this)
        val legend = TextView(this).apply { textSize = 11f; setText(R.string.it_graph_legend) }
        val results = TextView(this).apply { textSize = 12f; setTextIsSelectable(true) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (8 * dp).toInt())
            addView(instr); addView(status.apply { setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt()) })
            addView(graph); addView(legend)
            addView(results.apply { setPadding(0, (8 * dp).toInt(), 0, 0) })
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(resources.getStringArray(R.array.it_scenarios)[sc.ordinal])
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setCancelable(false)
            .setPositiveButton(R.string.stop, null)
            .setNeutralButton(R.string.it_open_settings, null)
            .setNegativeButton(R.string.it_eng_menu, null)
            .show()
        val pos = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        val neu = dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)
        val neg = dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)
        pos.setOnClickListener {
            if (runner.ui.value.running) runner.stop() else { runner.close(); dialog.dismiss() }
        }
        neu.setOnClickListener {
            if (runner.ui.value.dialerButton) {
                try { startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL)) } catch (e: Exception) { }
            } else openNetworkSettings()
        }
        neg.setOnClickListener {
            if (runner.ui.value.actionLabel != null) runner.userAction() else openEngineeringMenu()
        }
        var outcomeAsked = false
        val job = lifecycleScope.launch {
            runner.ui.collect { u ->
                instr.text = u.instruction
                status.text = u.status
                graph.setData(u.samples, u.marks)
                results.text = buildString {
                    append(u.lines.joinToString("\n\n"))
                    u.summary?.let { append("\n\n").append(getString(R.string.it_summary)).append("\n").append(it) }
                    if (!u.running && u.lines.isNotEmpty()) append("\n\n").append(getString(R.string.it_saved))
                }
                neu.visibility = if (u.showSettingsButtons || u.dialerButton) View.VISIBLE else View.GONE
                neu.setText(if (u.dialerButton) R.string.it_volte_open_dialer else R.string.it_open_settings)
                neg.visibility = if (u.showSettingsButtons || u.actionLabel != null) View.VISIBLE else View.GONE
                if (u.actionLabel != null) neg.text = u.actionLabel else neg.setText(R.string.it_eng_menu)
                if (u.askOutcome && !outcomeAsked) {
                    outcomeAsked = true
                    val opts = resources.getStringArray(R.array.it_outcomes)
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(R.string.it_outcome_title)
                        .setItems(opts) { _, i -> runner.setOutcome(opts[i]) }
                        .setOnCancelListener { runner.setOutcome(getString(R.string.it_outcome_skip)) }
                        .show()
                }
                pos.setText(if (u.running) R.string.stop else R.string.it_close)
            }
        }
        dialog.setOnDismissListener { job.cancel(); runner.close() }
        runner.start(sc, rounds, idle)
    }

    // ---------------- timeline / markers / export / clock ----------------

    private fun regLabel(r: RegState): String {
        val st = getString(when (r.state) {
            "registered" -> R.string.reg_registered
            "registered-roaming" -> R.string.reg_roaming
            "searching" -> R.string.reg_searching
            else -> R.string.reg_denied
        })
        return getString(if (r.domain == "CS") R.string.reg_cs else R.string.reg_ps, st, r.rat.ifEmpty { "–" })
    }

    private fun kindColor(k: String): Int = when (k) {
        Kind.EVENT -> Color.rgb(0xC6, 0x28, 0x28)
        Kind.INFER -> Color.rgb(0x7B, 0x3F, 0xE4)
        Kind.MODE, Kind.SERVICE -> Color.rgb(0x1A, 0x6E, 0x4A)
        Kind.REG, Kind.AREA -> Color.rgb(0x15, 0x65, 0xC0)
        Kind.MARK -> Color.rgb(0xD6, 0x12, 0x7E)
        Kind.CALL -> Color.rgb(0xA8, 0x55, 0x1B)
        Kind.PROBE -> Color.rgb(0xC7, 0x77, 0x00)
        else -> Color.GRAY
    }

    private fun kindLabel(k: String) = getString(when (k) {
        Kind.SESSION -> R.string.k_session; Kind.CLOCK -> R.string.k_clock; Kind.MODE -> R.string.k_mode
        Kind.SERVICE -> R.string.k_service; Kind.REG -> R.string.k_reg; Kind.CELL -> R.string.k_cell
        Kind.AREA -> R.string.k_area; Kind.IP -> R.string.k_ip; Kind.PDU -> R.string.k_pdu
        Kind.CALL -> R.string.k_call; Kind.PROBE -> R.string.k_probe; Kind.EVENT -> R.string.k_event
        Kind.INFER -> R.string.k_infer; Kind.MARK -> R.string.k_mark; else -> R.string.k_other
    })

    private fun renderTimeline(list: List<TimelineEntry>, hideCells: Boolean): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        val shown = list.filter { !(hideCells && it.kind == Kind.CELL) }.takeLast(400).reversed()
        if (shown.isEmpty()) return getString(R.string.timeline_empty)
        for (e in shown) {
            val start = sb.length
            sb.append(Timeline.timeLocal(e.t)).append("  ")
            val kStart = sb.length
            sb.append(kindLabel(e.kind))
            sb.setSpan(android.text.style.ForegroundColorSpan(kindColor(e.kind)), kStart, sb.length, 0)
            sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), kStart, sb.length, 0)
            sb.append("\n").append(e.text).append("\n\n")
            sb.setSpan(android.text.style.TypefaceSpan("monospace"), start, kStart, 0)
        }
        return sb
    }

    private fun showTimeline() {
        val dp = resources.displayMetrics.density
        val header = TextView(this).apply {
            textSize = 12f
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
        }
        val hide = CheckBox(this).apply { setText(R.string.timeline_hide_cells); isChecked = true; textSize = 12f }
        val body = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (8 * dp).toInt())
        }
        val scroll = android.widget.ScrollView(this).apply { addView(body) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(hide.also { (it.layoutParams as? LinearLayout.LayoutParams)?.marginStart = (16 * dp).toInt() })
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.6).toInt()))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.timeline_title)
            .setView(box)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.mark_title) { _, _ -> showMarkDialog() }
            .show()
        fun refresh() {
            header.text = buildString {
                append(ClockSync.last.value?.let { getString(R.string.clock_line, it.offsetMs, it.rttMs, it.server) }
                    ?: getString(R.string.clock_unsynced))
                if (!RecorderService.status.value.running) append("\n").append(getString(R.string.timeline_not_running))
            }
            body.text = renderTimeline(Timeline.entries.value, hide.isChecked)
        }
        hide.setOnCheckedChangeListener { _, _ -> refresh() }
        val job = lifecycleScope.launch { Timeline.entries.collect { refresh() } }
        dialog.setOnDismissListener { job.cancel() }
    }

    private fun showMarkDialog() {
        val presets = resources.getStringArray(R.array.mark_presets)
        val items = presets + getString(R.string.mark_custom)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mark_title)
            .setItems(items) { _, i ->
                if (i < presets.size) addMark(presets[i]) else {
                    val input = android.widget.EditText(this).apply { isSingleLine = true }
                    val dp = resources.displayMetrics.density
                    val wrap = android.widget.FrameLayout(this).apply {
                        setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0); addView(input)
                    }
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.mark_custom)
                        .setView(wrap)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { addMark(it) }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            .show()
    }

    private fun addMark(text: String) {
        val t = ClockSync.now()          // stamp at tap time, not after the dialog
        lifecycleScope.launch {
            Timeline.add(Kind.MARK, text, RecorderService.status.value.mode, t)
            Snackbar.make(b.root, getString(R.string.mark_added, Timeline.timeLocal(t), text), Snackbar.LENGTH_SHORT)
                .setAnchorView(b.bottomPanel).show()
        }
    }

    private fun syncClock() {
        lifecycleScope.launch {
            val r = ClockSync.sync()
            val msg = r?.let { getString(R.string.clock_line, it.offsetMs, it.rttMs, it.server) } ?: getString(R.string.clock_failed)
            if (r != null && RecorderService.status.value.running)
                Timeline.add(Kind.CLOCK, "Clock aligned manually: offset ${r.offsetMs} ms, RTT ${r.rttMs} ms")
            Snackbar.make(b.root, msg, Snackbar.LENGTH_LONG).setAnchorView(b.bottomPanel).show()
        }
    }

    private fun exportReport(sessionOnly: Boolean) {
        lifecycleScope.launch {
            val list = if (sessionOnly) Timeline.sessionEntries(Timeline.session)
                       else Timeline.since(ClockSync.now() - 24 * 3600_000L)
            if (list.isEmpty()) {
                Snackbar.make(b.root, R.string.timeline_empty, Snackbar.LENGTH_LONG).setAnchorView(b.bottomPanel).show()
                return@launch
            }
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date(list.first().t))
            val dir = java.io.File(cacheDir, "exports").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val csv = java.io.File(dir, "SignalMap_timeline_$stamp.csv")
            val txt = java.io.File(dir, "SignalMap_report_$stamp.txt")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                csv.writeText(Timeline.toCsv(list))
                val tests = ServiceStore.recent(this@MainActivity, 200)
                txt.writeText(Timeline.summary(list, "Signal Map report ($stamp)") +
                        if (tests.isNotEmpty()) "\nService tests (latest first):\n" + tests.joinToString("\n") { "  $it" } + "\n" else "")
            }
            val uris = arrayListOf(txt, csv).map {
                androidx.core.content.FileProvider.getUriForFile(this@MainActivity, "$packageName.files", it)
            }
            val send = android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                type = "text/plain"
                putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, ArrayList(uris))
                putExtra(android.content.Intent.EXTRA_SUBJECT, "Signal Map report $stamp")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(android.content.Intent.createChooser(send, getString(R.string.export_share)))
        }
    }

    // ---------------- network details ----------------

    private fun showDetails() {
        val dp = resources.displayMetrics.density
        val text = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), 0)
            setText(R.string.details_loading)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(text) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.details_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        lifecycleScope.launch {
            val snap = NetworkMonitor(this@MainActivity).snapshot()
            val samples = SignalReader(this@MainActivity).readAll()
            val ev = EventStore.events.value
            fun count(t: String) = ev.count { it.type == t }
            text.text = buildString {
                append(getString(R.string.details_radio)).append("\n")
                samples.forEach {
                    val tech = if (it.rat == "NR") "5G" else "4G"
                    append("  ${it.operatorName ?: it.mcc + "-" + it.mnc} (${it.mcc}-${it.mnc}) $tech · RSRP ${it.rsrp}")
                    it.sinr?.let { v -> append(" · SINR $v") }
                    append("\n")
                }
                append(getString(R.string.details_mode, modeLabel(snap.mode),
                    getString(if (snap.inService) R.string.in_service else R.string.mode_none))).append("\n")
                snap.ps?.let { append("  ").append(regLabel(it)).append("\n") }
                snap.cs?.let { append("  ").append(regLabel(it)).append("\n") }
                if (snap.cs == null && snap.ps == null && android.os.Build.VERSION.SDK_INT < 30)
                    append("  ").append(getString(R.string.reg_needs_11)).append("\n")
                snap.cell?.let { append("  ").append(getString(R.string.details_cell)).append(": ").append(it.desc).append("\n") }
                append("\n")

                append(getString(R.string.details_data)).append("\n")
                append("  ").append(
                    if (snap.probe.ok) getString(R.string.details_probe_ok, snap.probe.ms)
                    else getString(R.string.details_probe_fail, snap.probe.error ?: "–")
                ).append("\n\n")

                append(getString(R.string.details_pdu)).append("\n")
                val p = snap.pdu
                if (p == null) append("  –\n") else {
                    append("  ${getString(R.string.details_stack)}: ${p.stack}\n")
                    if (p.ipv4.isNotEmpty()) append("  IPv4: ${p.ipv4.joinToString()}\n")
                    if (p.ipv6.isNotEmpty()) append("  IPv6: ${p.ipv6.joinToString()}\n")
                    append("  MTU: ${if (p.mtu > 0) p.mtu else "–"}\n")
                    append("  DNS: ${p.dns.joinToString().ifEmpty { "–" }}\n")
                    append("  ${getString(R.string.details_cgnat)}: ${getString(if (p.cgnat) R.string.yes else R.string.no)}\n")
                    p.iface?.let { append("  ${getString(R.string.details_iface)}: $it\n") }
                }
                snap.egress?.let {
                    append("  ${getString(R.string.details_egress)}: ${it.ip}\n")
                    append("    ${listOfNotNull(it.org, it.city, it.country).joinToString(" · ")}\n")
                }
                append("\n").append(ClockSync.last.value?.let { getString(R.string.clock_line, it.offsetMs, it.rttMs, it.server) }
                    ?: getString(R.string.clock_unsynced)).append("\n")
                append("\n").append(getString(R.string.details_events, count(EventType.NO_SERVICE),
                    count(EventType.FALLBACK), count(EventType.DATA_FAIL), count(EventType.PDU_CHANGE)))
            }
        }
    }

    // ---------------- service tests (DNS / HTTP / HTTPS / FTP / SFTP) ----------------

    private var serviceJob: Job? = null

    private fun confirmServiceTests() {
        if (serviceJob?.isActive == true) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.svc_title)
            .setMessage(R.string.svc_confirm)
            .setPositiveButton(R.string.speed_run) { _, _ -> runServiceTests() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun svcName(t: String) = getString(when (t) {
        "DNS" -> R.string.svc_dns; "HTTP" -> R.string.svc_http; "HTTPS" -> R.string.svc_https
        "HTTP_DL" -> R.string.svc_http_dl; "FTP_DL" -> R.string.svc_ftp_dl; "FTP_UL" -> R.string.svc_ftp_ul
        "SFTP" -> R.string.svc_sftp; else -> R.string.svc_all
    })

    private fun formatResult(r: ServiceResult): String = buildString {
        append(if (r.ok) "✅ " else "❌ ").append(svcName(r.test))
        if (!r.ok && r.error != null) append(" · ").append(r.error)
        val parts = mutableListOf<String>()
        when (r.test) {
            "DNS" -> {
                r.dnsMs?.let { parts += getString(R.string.svc_median, it) }
                r.totalMs?.let { parts += getString(R.string.svc_slowest, it) }
            }
            else -> {
                r.mbps?.let { parts += String.format(java.util.Locale.US, "%.1f Mbps", it) }
                r.dnsMs?.let { parts += "DNS $it ms" }
                r.connectMs?.let { parts += (if (r.test.startsWith("FTP") || r.test == "SFTP") getString(R.string.svc_login) else "TCP") + " $it ms" }
                r.tlsMs?.let { parts += "TLS $it ms" }
                r.ttfbMs?.let { parts += getString(R.string.svc_ttfb, it) }
                if (r.mbps == null) r.totalMs?.let { parts += getString(R.string.svc_total, it) }
                r.bytes?.let { b -> parts += if (b >= 1_048_576) String.format(java.util.Locale.US, "%.1f MB", b / 1_048_576.0) else "${b / 1024} KB" }
                r.protocol?.let { parts += it }
            }
        }
        if (parts.isNotEmpty()) append("\n   ").append(parts.joinToString(" · "))
        r.detail?.let { d -> append("\n   ").append(d.replace("\n", "\n   ")) }
    }

    private fun runServiceTests() {
        val dp = resources.displayMetrics.density
        val text = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), 0)
            setText(R.string.speed_connecting)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(text) }
        val tests = ServiceTests(this)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.svc_title)
            .setView(scroll)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> tests.cancel(); serviceJob?.cancel() }
            .show()

        serviceJob = lifecycleScope.launch {
            val locJob = async { if (hasLocation()) currentLocation() else null }
            val samples = SignalReader(this@MainActivity).readAll()
            val plmn = dataPlmn()
            val sample = samples.filter { "${it.mcc}-${it.mnc}" == plmn || plmn == null }
                .let { l -> l.firstOrNull { it.rat == "NR" } ?: l.firstOrNull() }
            val mode = RecorderService.status.value.mode
                ?: sample?.let { if (it.rat == "NR") "5G" else "4G" }
            val header = sample?.let {
                getString(R.string.speed_network, it.operatorName ?: "${it.mcc}-${it.mnc}",
                    mode ?: "", it.rsrp.toString())
            } ?: ""
            val lines = mutableListOf<String>()
            fun render(extra: String? = null) {
                text.text = buildString {
                    if (header.isNotEmpty()) append(header).append("\n\n")
                    append(lines.joinToString("\n\n"))
                    extra?.let { append("\n\n").append(it) }
                }
            }
            render(getString(R.string.svc_running))
            val cfg = ServiceConfig.load(this@MainActivity)
            val results = mutableListOf<ServiceResult>()
            tests.runAll(cfg) { r ->
                results += r
                runOnUiThread { lines += formatResult(r); render(getString(R.string.svc_running)) }
            }
            val loc = locJob.await()
            for (r in results) {
                ServiceStore.add(
                    this@MainActivity, r,
                    loc?.let { Grid.key(it.latitude) }, loc?.let { Grid.key(it.longitude) },
                    sample?.let { "${it.mcc}-${it.mnc}" }, sample?.operatorName, mode, sample?.rsrp
                )
            }
            render(getString(R.string.svc_saved, results.count { it.ok }, results.size))
            dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.setText(android.R.string.ok)
        }
    }

    private fun editServers() {
        val c = ServiceConfig.load(this)
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0)
        }
        fun field(label: String, value: String, password: Boolean = false): android.widget.EditText {
            box.addView(TextView(this).apply { text = label; textSize = 12f; setPadding(0, (8 * dp).toInt(), 0, 0) })
            val e = android.widget.EditText(this).apply {
                setText(value); textSize = 14f; isSingleLine = true
                if (password) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            box.addView(e)
            return e
        }
        val dns = field(getString(R.string.svc_cfg_dns), c.dnsDomains)
        val http = field("HTTP URL", c.httpUrl)
        val https = field(getString(R.string.svc_cfg_https), c.httpsUrl)
        val dl = field(getString(R.string.svc_cfg_dl), c.downloadUrl)
        val ftpHost = field("FTP host", c.ftpHost)
        val ftpUser = field("FTP user", c.ftpUser)
        val ftpPass = field("FTP password", c.ftpPass, true)
        val ftpFile = field(getString(R.string.svc_cfg_ftp_file), c.ftpFile)
        val ftpUp = field(getString(R.string.svc_cfg_ftp_up), c.ftpUploadDir)
        val sftpHost = field("SFTP host", c.sftpHost)
        val sftpPort = field("SFTP port", c.sftpPort.toString())
        val sftpUser = field("SFTP user", c.sftpUser)
        val sftpPass = field("SFTP password", c.sftpPass, true)
        val sftpFile = field(getString(R.string.svc_cfg_sftp_file), c.sftpFile)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.svc_servers)
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                ServiceConfig.save(this, ServiceConfig(
                    http.text.toString().trim(), https.text.toString().trim(), dl.text.toString().trim(),
                    ftpHost.text.toString().trim(), ftpUser.text.toString(), ftpPass.text.toString(),
                    ftpFile.text.toString().trim(), ftpUp.text.toString().trim(),
                    sftpHost.text.toString().trim(), sftpPort.text.toString().toIntOrNull() ?: 22,
                    sftpUser.text.toString(), sftpPass.text.toString(), sftpFile.text.toString().trim(),
                    dns.text.toString().trim()
                ))
            }
            .setNeutralButton(R.string.svc_reset) { _, _ -> ServiceConfig.save(this, ServiceConfig()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showHistory() {
        lifecycleScope.launch {
            val lines = ServiceStore.recent(this@MainActivity, 60)
            val dp = resources.displayMetrics.density
            val text = TextView(this@MainActivity).apply {
                textSize = 12f
                setTextIsSelectable(true)
                setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), 0)
                text = if (lines.isEmpty()) getString(R.string.svc_no_history) else lines.joinToString("\n")
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.svc_history)
                .setView(android.widget.ScrollView(this@MainActivity).apply { addView(text) })
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    // ---------------- speed test ----------------

    private var speedJob: Job? = null

    private fun confirmSpeedTest() {
        if (speedJob?.isActive == true) return
        if (!hasLocation()) {
            permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_PHONE_STATE))
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.speed_confirm_title)
            .setMessage(R.string.speed_confirm)
            .setPositiveButton(R.string.speed_run) { _, _ -> runSpeedTest() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentLocation(): Location? = withTimeoutOrNull(15_000L) {
        suspendCancellableCoroutine { cont ->
            LocationServices.getFusedLocationProviderClient(this@MainActivity)
                .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                .addOnFailureListener { if (cont.isActive) cont.resume(null) }
        }
    }

    /** Operator (PLMN) that carries mobile data right now. */
    private fun dataPlmn(): String? = try {
        val tm = getSystemService(TelephonyManager::class.java)
        val id = SubscriptionManager.getDefaultDataSubscriptionId()
        val t = if (id != SubscriptionManager.INVALID_SUBSCRIPTION_ID) tm.createForSubscriptionId(id) else tm
        t.networkOperator?.takeIf { it.length >= 5 }?.let { it.take(3) + "-" + it.drop(3) }
    } catch (e: Exception) {
        null
    }

    private fun runSpeedTest() {
        val dp = resources.displayMetrics.density
        val text = TextView(this).apply {
            textSize = 15f
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), 0)
            setText(R.string.speed_connecting)
        }
        val test = SpeedTest(this)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.speed_title)
            .setView(text)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> speedJob?.cancel(); test.cancelAll() }
            .show()

        speedJob = lifecycleScope.launch {
            // Where and on what network, taken at the start of the test.
            val locJob = async { if (hasLocation()) currentLocation() else null }
            val samples = SignalReader(this@MainActivity).readAll()
            val plmn = dataPlmn()
            val sample = samples.filter { "${it.mcc}-${it.mnc}" == plmn || plmn == null }
                .let { l -> l.firstOrNull { it.rat == "NR" } ?: l.firstOrNull() }

            var ping = -1; var down = -1.0; var up = -1.0
            fun render(extra: String? = null) {
                text.text = buildString {
                    sample?.let {
                        append(getString(R.string.speed_network, it.operatorName ?: "${it.mcc}-${it.mnc}",
                            if (it.rat == "NR") "5G" else "4G", it.rsrp.toString()))
                        append("\n\n")
                    }
                    if (ping >= 0) append(getString(R.string.speed_ping, ping)).append("\n")
                    if (down >= 0) append(getString(R.string.speed_down, down)).append("\n")
                    if (up >= 0) append(getString(R.string.speed_up, up)).append("\n")
                    extra?.let { append("\n").append(it) }
                }
            }

            try {
                val r = test.run { phase, v ->
                    runOnUiThread {
                        when (phase) {
                            SpeedTest.Phase.CONNECTING -> {}
                            SpeedTest.Phase.PING -> ping = v.toInt()
                            SpeedTest.Phase.DOWNLOAD -> down = v
                            SpeedTest.Phase.UPLOAD -> up = v
                        }
                        render()
                    }
                }
                ping = r.pingMs; down = r.downMbps; up = r.upMbps
                val loc = locJob.await()
                val note = if (loc != null && sample != null) {
                    SpeedStore.add(
                        SpeedRecord(
                            Grid.key(loc.latitude), Grid.key(loc.longitude), sample.mcc, sample.mnc,
                            sample.operatorName, sample.rat, sample.rsrp, r.downMbps, r.upMbps, r.pingMs
                        )
                    )
                    uploadPendingSpeed()
                    getString(R.string.speed_saved)
                } else getString(R.string.speed_no_location)
                render(getString(R.string.speed_data, r.dataUsedMb) + "\n" + note)
            } catch (e: SpeedTest.NoMobileDataException) {
                render(getString(R.string.speed_no_mobile))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                render(getString(R.string.speed_failed, e.message ?: e.javaClass.simpleName))
            }
            dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.setText(android.R.string.ok)
        }
    }

    private suspend fun uploadPendingSpeed() {
        if (!SupabaseApi.isConfigured) return
        val list = SpeedStore.pending()
        if (list.isNotEmpty() && SupabaseApi.uploadSpeed(list)) SpeedStore.dropPending(list.size)
    }

    // ---------------- recording ----------------

    private fun hasLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    private fun startRecording() {
        val needed = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        // Ask once; when called back from the permission result (pendingStart == true) just go on.
        if (missing.isNotEmpty() && !pendingStart) {
            pendingStart = true
            permLauncher.launch(missing.toTypedArray())
            return
        }
        if (!hasLocation()) {
            Snackbar.make(b.root, R.string.need_location, Snackbar.LENGTH_LONG).show()
            return
        }
        RecorderService.start(this)
    }

    private fun renderStatus(s: RecorderStatus) {
        b.recordButton.setText(if (s.running) R.string.stop else R.string.start)
        b.markButton.visibility = if (s.running) View.VISIBLE else View.GONE
        b.recordButton.setIconResource(if (s.running) R.drawable.ic_stop else R.drawable.ic_record)
        if (!s.running && s.recorded == 0 && LocalStore.cells.value.isEmpty()) {
            b.statusText.setText(R.string.status_idle)
            return
        }
        val now = if (!s.running) "" else if (s.waitingGps) getString(R.string.waiting_gps)
        else if (s.latest.isEmpty()) getString(R.string.no_signal) else s.latest.joinToString("\n") {
            val tech = if (it.rat == "NR") "5G ${it.mode ?: ""}".trim() else "4G"
            "${it.operatorName ?: it.mcc + "-" + it.mnc} $tech · RSRP ${it.rsrp} dBm" +
                    (it.sinr?.let { v -> " · SINR $v dB" } ?: "")
        }
        b.statusText.text = buildString {
            if (now.isNotEmpty()) append(now).append("\n")
            if (s.running && (s.probeOk + s.probeFail) > 0) {
                append(getString(R.string.status_probe, s.probeOk, s.probeOk + s.probeFail,
                    s.lastProbeMs?.let { "$it ms" } ?: (s.lastProbeError ?: "–"), s.events)).append("\n")
            }
            if (SupabaseApi.isConfigured) {
                append(getString(R.string.status_counts, s.recorded, s.uploaded, s.pending))
                s.lastError?.let { append("\n").append(it) }
            } else {
                append(getString(R.string.status_local, LocalStore.pendingCount.value, LocalStore.cells.value.size))
            }
        }
        if (s.latest.isNotEmpty()) refreshOperators()
        // New uploads: reload what's on screen so the user sees their contribution.
        if (s.uploaded > lastUploaded) { lastUploaded = s.uploaded; scheduleLoad() }
    }
}
