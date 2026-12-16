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
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.SupportMapFragment
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.Polygon
import com.google.android.gms.maps.model.PolygonOptions
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var map: GoogleMap? = null

    /** All cells loaded so far, keyed by "lat|lon|plmn|rat". */
    private val cells = HashMap<String, GridStat>()
    private val polygons = mutableListOf<Polygon>()

    private var operators: List<Pair<String, String>> = emptyList()   // plmn -> label
    private var selectedPlmn: String? = null
    private var ratFilter: String? = null          // null = best of 4G/5G
    private var metric = Metric.COVERAGE
    private var loadJob: Job? = null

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
    private var pendingStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        if (!SupabaseApi.isConfigured) b.configWarning.visibility = View.VISIBLE

        val frag = supportFragmentManager.findFragmentById(R.id.map) as SupportMapFragment
        frag.getMapAsync { onMapReady(it) }

        setupControls()
        buildLegend()

        b.recordButton.setOnClickListener {
            if (RecorderService.status.value.running) RecorderService.stop(this)
            else startRecording()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RecorderService.status.collect { renderStatus(it) }
            }
        }
    }

    // ---------------- map ----------------

    private fun onMapReady(m: GoogleMap) {
        map = m
        m.uiSettings.isZoomControlsEnabled = false
        m.uiSettings.isMapToolbarEnabled = false
        m.setOnCameraIdleListener { scheduleLoad() }
        m.setOnPolygonClickListener { p -> (p.tag as? GridStat)?.let { showCellInfo(it) } }
        // Start over Belgrade until we know where the user is.
        m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(44.8125, 20.4612), 14f))

        if (hasLocation()) enableMyLocation()
        else permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
    }

    @SuppressLint("MissingPermission")
    private fun enableMyLocation() {
        val m = map ?: return
        if (!hasLocation()) return
        m.isMyLocationEnabled = true
        LocationServices.getFusedLocationProviderClient(this).lastLocation.addOnSuccessListener { loc ->
            if (loc != null) m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(loc.latitude, loc.longitude), 15f))
        }
    }

    private fun scheduleLoad() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            delay(300)
            val m = map ?: return@launch
            if (m.cameraPosition.zoom < 12.5f) {
                b.zoomHint.visibility = View.VISIBLE
                clearPolygons()
                return@launch
            }
            b.zoomHint.visibility = View.GONE
            val bounds = m.projection.visibleRegion.latLngBounds
            val rows = SupabaseApi.loadGrid(
                bounds.southwest.latitude, bounds.southwest.longitude,
                bounds.northeast.latitude, bounds.northeast.longitude
            )
            rows.forEach { cells["${it.lat}|${it.lon}|${it.plmn}|${it.rat}"] = it }
            refreshOperators()
            redraw()
        }
    }

    private fun clearPolygons() {
        polygons.forEach { it.remove() }
        polygons.clear()
    }

    private fun redraw() {
        val m = map ?: return
        clearPolygons()
        val plmn = selectedPlmn ?: return
        val bounds = m.projection.visibleRegion.latLngBounds

        val shown = cells.values
            .filter { it.plmn == plmn && (ratFilter == null || it.rat == ratFilter) }
            .filter { bounds.contains(LatLng(it.lat + Grid.STEP / 2, it.lon + Grid.STEP / 2)) }
            // "4G + 5G": keep the stronger one per cell
            .groupBy { it.lat to it.lon }
            .map { (_, list) -> list.maxBy { it.avgRsrp } }

        for (s in shown) {
            val color = SignalColors.colorFor(s, metric) ?: continue
            val d = Grid.STEP
            val p = m.addPolygon(
                PolygonOptions()
                    .add(
                        LatLng(s.lat, s.lon), LatLng(s.lat + d, s.lon),
                        LatLng(s.lat + d, s.lon + d), LatLng(s.lat, s.lon + d)
                    )
                    .fillColor(SignalColors.withAlpha(color, 150))
                    .strokeColor(SignalColors.withAlpha(Color.WHITE, 90))
                    .strokeWidth(1f)
                    .clickable(true)
            )
            p.tag = s
            polygons += p
        }
        b.emptyHint.visibility =
            if (shown.isEmpty() && b.zoomHint.visibility != View.VISIBLE) View.VISIBLE else View.GONE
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

    /** Operator list = everything seen in loaded data + the operators of this phone's SIMs. */
    private fun refreshOperators() {
        val names = LinkedHashMap<String, String>()
        RecorderService.status.value.latest.forEach {
            names["${it.mcc}-${it.mnc}"] = it.operatorName ?: "${it.mcc}-${it.mnc}"
        }
        cells.values.sortedByDescending { it.samples }.forEach {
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
        if (!s.running && s.recorded == 0) {
            b.statusText.setText(R.string.status_idle)
            return
        }
        val now = if (s.latest.isEmpty()) getString(R.string.no_signal) else s.latest.joinToString("\n") {
            val tech = if (it.rat == "NR") "5G" else "4G"
            "${it.operatorName ?: it.mcc + "-" + it.mnc} $tech · RSRP ${it.rsrp} dBm" +
                    (it.sinr?.let { v -> " · SINR $v dB" } ?: "")
        }
        b.statusText.text = buildString {
            append(now)
            append("\n")
            append(getString(R.string.status_counts, s.recorded, s.uploaded, s.pending))
            s.lastError?.let { append("\n").append(it) }
        }
        if (s.latest.isNotEmpty()) refreshOperators()
        // New uploads: reload what's on screen so the user sees their contribution.
        if (s.uploaded > lastUploaded) { lastUploaded = s.uploaded; scheduleLoad() }
    }
    private var lastUploaded = 0
}
