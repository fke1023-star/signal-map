package app.signalmap

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val map: MapView get() = b.map
    private var myLocation: MyLocationNewOverlay? = null

    /** Cells from the shared server, keyed by "lat|lon|plmn|rat". */
    private val serverCells = HashMap<String, GridStat>()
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

        // Optional: start measuring as soon as the app opens.
        if (savedInstanceState == null && Settings.autoStart(this) && !RecorderService.status.value.running) {
            startRecording()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { RecorderService.status.collect { renderStatus(it) } }
                launch {
                    LocalStore.cells.collect {
                        refreshOperators()
                        redraw()
                    }
                }
            }
        }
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
            rows.forEach { serverCells["${it.lat}|${it.lon}|${it.plmn}|${it.rat}"] = it }
            refreshOperators()
            redraw()
        }
    }

    private fun clearPolygons() {
        map.overlays.removeAll(polygons.toSet())
        polygons.clear()
    }

    /** Server data, with this phone's own cells filling the gaps (or everything, when offline). */
    private fun allCells(): Collection<GridStat> {
        val merged = HashMap<String, GridStat>(LocalStore.cells.value)
        merged.putAll(serverCells)
        return merged.values
    }

    private fun redraw() {
        clearPolygons()
        val plmn = selectedPlmn
        if (plmn == null || map.zoomLevelDouble < 13.0) { map.invalidate(); updateEmptyHint(0); return }
        val bb = map.boundingBox

        val shown = allCells()
            .filter { it.plmn == plmn && (ratFilter == null || it.rat == ratFilter) }
            .filter {
                it.lat + Grid.STEP >= bb.latSouth && it.lat <= bb.latNorth &&
                        it.lon + Grid.STEP >= bb.lonWest && it.lon <= bb.lonEast
            }
            // "4G + 5G": keep the stronger one per cell
            .groupBy { it.lat to it.lon }
            .map { (_, list) -> list.maxBy { it.avgRsrp } }

        // Insert below the my-location dot.
        val insertAt = 0
        for (s in shown) {
            val color = SignalColors.colorFor(s, metric) ?: continue
            val d = Grid.STEP
            val p = Polygon(map).apply {
                points = listOf(
                    GeoPoint(s.lat, s.lon), GeoPoint(s.lat + d, s.lon),
                    GeoPoint(s.lat + d, s.lon + d), GeoPoint(s.lat, s.lon + d),
                    GeoPoint(s.lat, s.lon)
                )
                fillPaint.color = SignalColors.withAlpha(color, 150)
                outlinePaint.color = SignalColors.withAlpha(Color.WHITE, 110)
                outlinePaint.strokeWidth = 1.5f
                infoWindow = null
                setOnClickListener { _, _, _ -> showCellInfo(s); true }
            }
            map.overlays.add(insertAt, p)
            polygons += p
        }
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

    // ---------------- controls ----------------

    private fun setupControls() {
        b.ratGroup.check(R.id.ratAll)
        b.ratGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            ratFilter = when (id) { R.id.rat4g -> "LTE"; R.id.rat5g -> "NR"; else -> null }
            redraw()
        }
        b.metricGroup.check(R.id.metricCoverage)
        b.metricGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            metric = if (id == R.id.metricQuality) Metric.QUALITY else Metric.COVERAGE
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
        val labels = if (metric == Metric.COVERAGE) SignalColors.rsrpLabels else SignalColors.sinrLabels
        b.legendTitle.setText(if (metric == Metric.COVERAGE) R.string.legend_rsrp else R.string.legend_sinr)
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
        b.recordButton.setIconResource(if (s.running) R.drawable.ic_stop else R.drawable.ic_record)
        if (!s.running && s.recorded == 0 && LocalStore.cells.value.isEmpty()) {
            b.statusText.setText(R.string.status_idle)
            return
        }
        val now = if (!s.running) "" else if (s.waitingGps) getString(R.string.waiting_gps)
        else if (s.latest.isEmpty()) getString(R.string.no_signal) else s.latest.joinToString("\n") {
            val tech = if (it.rat == "NR") "5G" else "4G"
            "${it.operatorName ?: it.mcc + "-" + it.mnc} $tech · RSRP ${it.rsrp} dBm" +
                    (it.sinr?.let { v -> " · SINR $v dB" } ?: "")
        }
        b.statusText.text = buildString {
            if (now.isNotEmpty()) append(now).append("\n")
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
