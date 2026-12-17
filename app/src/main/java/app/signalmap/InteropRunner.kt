package app.signalmap

import android.content.Context
import android.net.Network
import android.telephony.TelephonyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** One high-rate probe sample (user-plane reachability over mobile data). */
data class Sample(val t: Long, val ok: Boolean, val ms: Int)

/** Something to draw as a vertical line on the graph (mode change, cell change). */
data class GraphMark(val t: Long, val label: String)

enum class Scenario { LEGACY_RT, SA_RT, MOBILITY, CALL, SR, VOLTE }

/**
 * Interworking test runner. The phone cannot trigger most inter-RAT procedures itself, so the
 * tester performs the action (network-mode setting, walking, calling); the runner detects it,
 * times it and judges it:
 *  - registration on the target RAT, data recovery time, longest user-plane gap
 *  - IP continuity and TAC/LAC change (context transfer vs re-attach)
 * Service Request (idle -> connected) is fully automatic.
 */
class InteropRunner(private val ctx: Context, private val scope: CoroutineScope) {

    data class Ui(
        val instruction: String = "",
        val status: String = "",
        val lines: List<String> = emptyList(),
        val samples: List<Sample> = emptyList(),
        val marks: List<GraphMark> = emptyList(),
        val running: Boolean = false,
        val summary: String? = null,
        val showSettingsButtons: Boolean = false,
        val actionLabel: String? = null,     // VoLTE: "ringback heard" / "answered"
        val dialerButton: Boolean = false,
        val askOutcome: Boolean = false
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui

    private val monitor = NetworkMonitor(ctx)
    private var job: Job? = null
    private var probeJob: Job? = null
    private val samples = ArrayList<Sample>()
    private val marks = ArrayList<GraphMark>()
    @Volatile private var lastOkAt = 0L
    @Volatile private var http: OkHttpClient? = null
    private var httpFor: Network? = null

    private var callStartAt = 0L
    private var callEndAt = 0L

    private fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)

    private fun label(m: String?) = when (m) {
        Mode.SA -> "5G SA"; Mode.NSA -> "5G NSA"; Mode.LTE -> "LTE"; Mode.LEGACY -> "2G/3G"; Mode.NONE -> "no service"
        else -> m ?: "?"
    }

    private val listener = object : NetworkMonitor.Listener {
        override fun onModeChanged(from: String, to: String) { mark("${label(from)}→${label(to)}") }
        override fun onServiceChanged(inService: Boolean) { if (!inService) mark("OOS") }
        override fun onPduChanged(info: PduInfo) {}
        override fun onCellChanged(old: ServingCell?, new: ServingCell) {
            if (old != null) mark(if (old.area != new.area) "${new.area}" else "HO")
            cellChanges++
        }
        override fun onCallState(state: Int) {
            val now = System.currentTimeMillis()
            if (state == TelephonyManager.CALL_STATE_IDLE) { callEndAt = now; mark("call end") }
            else if (callStartAt == 0L || callEndAt > callStartAt) { callStartAt = now; mark("call") }
        }
    }
    @Volatile private var cellChanges = 0

    private fun mark(label: String) {
        synchronized(marks) { marks += GraphMark(System.currentTimeMillis(), label) }
    }

    private fun log(line: String) {
        _ui.value = _ui.value.copy(lines = _ui.value.lines + line)
        scope.launch { Timeline.add(Kind.INFER, "Test: $line", monitor.mode) }
    }

    private fun status(text: String) { _ui.value = _ui.value.copy(status = text) }
    private fun instruct(text: String, settings: Boolean = _ui.value.showSettingsButtons) {
        _ui.value = _ui.value.copy(instruction = text, showSettingsButtons = settings)
    }

    // ---------- high-rate probe (every 250 ms) ----------

    private fun client(n: Network): OkHttpClient {
        if (httpFor != n || http == null) {
            http = OkHttpClient.Builder()
                .socketFactory(n.socketFactory)
                .dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String) = n.getAllByName(hostname).toList()
                })
                .callTimeout(1_200, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
            httpFor = n
        }
        return http!!
    }

    private fun startProbe() {
        probeJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val t0 = System.currentTimeMillis()
                val n = monitor.network
                var ok = false; var ms = -1
                if (n != null) {
                    try {
                        client(n).newCall(Request.Builder().url("http://connectivitycheck.gstatic.com/generate_204").build())
                            .execute().use { ok = it.code == 204 }
                        ms = (System.currentTimeMillis() - t0).toInt()
                    } catch (e: Exception) { ok = false }
                }
                if (ok) lastOkAt = System.currentTimeMillis()
                synchronized(samples) {
                    samples += Sample(t0, ok, ms)
                    val cut = t0 - 120_000
                    while (samples.isNotEmpty() && samples.first().t < cut) samples.removeAt(0)
                }
                pushGraph()
                val left = 250 - (System.currentTimeMillis() - t0)
                if (left > 0) delay(left)
            }
        }
    }

    private fun pushGraph() {
        val sm = synchronized(samples) { samples.toList() }
        val mk = synchronized(marks) { marks.toList() }
        val last = sm.lastOrNull()
        val gapNow = if (last != null && !last.ok && lastOkAt > 0) System.currentTimeMillis() - lastOkAt else 0
        _ui.value = _ui.value.copy(
            samples = sm, marks = mk,
            status = buildString {
                append(label(monitor.mode))
                monitor.ps?.let { append(" · PS ").append(it.state).append(if (it.rat.isNotEmpty()) " ${it.rat}" else "") }
                monitor.cell?.area?.let { append(" · ").append(it) }
                append("\n")
                append(if (last?.ok == true) "probe ${last.ms} ms" else if (gapNow > 0) "NO DATA ${gapNow / 1000.0}s" else "probe –")
            }
        )
    }

    /** Longest run of failed probes (ms) between [from] and [to]. */
    private fun longestGap(from: Long, to: Long): Long {
        val sm = synchronized(samples) { samples.filter { it.t in from..to } }
        var best = 0L; var gapStart = -1L; var lastOk = -1L
        for (x in sm) {
            if (x.ok) {
                if (gapStart >= 0) { best = maxOf(best, x.t - (if (lastOk >= 0) lastOk else gapStart)); gapStart = -1 }
                lastOk = x.t
            } else if (gapStart < 0) gapStart = x.t
        }
        if (gapStart >= 0) best = maxOf(best, to - (if (lastOk >= 0) lastOk else gapStart))
        return best
    }

    // ---------- lifecycle ----------

    fun start(sc: Scenario, rounds: Int, idleSec: Int) {
        if (_ui.value.running) return
        samples.clear(); marks.clear(); cellChanges = 0
        _ui.value = Ui(running = true)
        job = scope.launch {
            monitor.start(listener)
            val waitNet = System.currentTimeMillis()
            while (monitor.network == null && System.currentTimeMillis() - waitNet < 10_000) delay(200)
            monitor.pollServiceState(); monitor.updateMode()
            if (monitor.network == null) {
                instruct(s(R.string.it_no_data)); finish(null); return@launch
            }
            if (!ClockSync.synced) ClockSync.sync()
            Timeline.add(Kind.MARK, "Interworking test started: $sc", monitor.mode)
            startProbe()
            delay(1_500)
            try {
                when (sc) {
                    Scenario.LEGACY_RT -> roundTrip(rounds, legacy = true)
                    Scenario.SA_RT -> roundTrip(rounds, legacy = false)
                    Scenario.MOBILITY -> mobility()
                    Scenario.CALL -> callTest()
                    Scenario.SR -> serviceRequest(rounds, idleSec)
                    Scenario.VOLTE -> volteTest()
                }
            } finally {
                Timeline.add(Kind.MARK, "Interworking test ended: $sc", monitor.mode)
            }
        }
    }

    fun stop() {
        stopRequested = true
    }
    @Volatile private var stopRequested = false

    fun close() {
        job?.cancel(); probeJob?.cancel(); monitor.stop()
        _ui.value = _ui.value.copy(running = false)
    }

    private fun finish(summary: String?) {
        probeJob?.cancel()
        monitor.stop()
        _ui.value = _ui.value.copy(running = false, summary = summary, showSettingsButtons = false)
        if (summary != null) scope.launch { Timeline.add(Kind.INFER, "Test summary: $summary", null) }
    }

    private suspend fun save(test: String, ok: Boolean, detail: String, totalMs: Int? = null) {
        ServiceStore.add(ctx, ServiceResult(test, ok, if (ok) null else "see detail", totalMs = totalMs, detail = detail),
            null, null, null, null, monitor.mode, null)
    }

    // ---------- VoLTE manual MO call ----------

    @Volatile private var userMarks = 0
    @Volatile private var ringAt = 0L
    @Volatile private var answerAt = 0L
    @Volatile private var outcome: String? = null

    /** Tester taps: 1st = ringback heard, 2nd = called party answered. */
    fun userAction() {
        if (callStartAt == 0L || callEndAt > callStartAt) return
        val now = System.currentTimeMillis()
        when (userMarks) {
            0 -> { ringAt = now; mark("ringback"); log("Ringback heard ${now - callStartAt} ms after dialling") }
            1 -> { answerAt = now; mark("answered"); log("Answered ${now - callStartAt} ms after dialling") }
        }
        userMarks++
        _ui.value = _ui.value.copy(actionLabel = if (userMarks == 1) s(R.string.it_volte_answered) else null)
    }

    fun setOutcome(o: String) { outcome = o }

    private fun services(r: RegState?) = r?.let { "${it.state}${if (it.rat.isNotEmpty()) " ${it.rat}" else ""}${if (it.services.isNotEmpty()) " [${it.services}]" else ""}" } ?: "?"

    private suspend fun volteTest() {
        stopRequested = false
        val reader = SignalReader(ctx)
        monitor.pollServiceState()
        val modeBefore = monitor.mode
        val voiceBefore = monitor.voiceRat()
        val ims = monitor.imsVisible()
        val sig = reader.readAll().firstOrNull()
        log(buildString {
            append("Before call: data ${label(modeBefore)} · voice RAT ${voiceBefore.ifEmpty { "?" }}")
            append("\nPS ${services(monitor.ps)} · CS ${services(monitor.cs)}")
            if (monitor.ps?.services?.contains("VOICE") == true) append("\n→ PS domain lists VOICE: network likely signals IMS voice over PS (VoPS)")
            append("\nIMS PDN: ").append(when (ims) { true -> "visible (established)"; false -> "not visible to apps (normal on Android)"; null -> "?" })
            sig?.let { append("\nRSRP ${it.rsrp}${it.sinr?.let { v -> " · SINR $v" } ?: ""}") }
            monitor.cell?.let { append("\n${it.desc}") }
        })
        callStartAt = 0; callEndAt = 0; userMarks = 0; ringAt = 0; answerAt = 0; outcome = null
        instruct(s(R.string.it_volte_dial), settings = false)
        _ui.value = _ui.value.copy(dialerButton = true, actionLabel = null)
        val t0 = System.currentTimeMillis()
        while (callStartAt == 0L) {
            if (stopRequested || System.currentTimeMillis() - t0 > 300_000) { finish(null); return }
            delay(200)
        }
        val start = callStartAt
        val modeAtCall = monitor.mode
        val cellsAtStart = cellChanges
        instruct(s(R.string.it_volte_in_call), settings = false)
        _ui.value = _ui.value.copy(dialerButton = false, actionLabel = s(R.string.it_volte_ringback))
        val voiceSeq = mutableListOf<Pair<Long, String>>()
        val modeSeq = mutableListOf<Pair<Long, String>>()
        val rsrp = mutableListOf<Int>(); val sinr = mutableListOf<Int>()
        var lastSig = 0L
        while (callEndAt <= start && !stopRequested) {
            val now = System.currentTimeMillis()
            val v = monitor.voiceRat()
            if (voiceSeq.lastOrNull()?.second != v) { voiceSeq += now to v; if (voiceSeq.size > 1) mark("voice $v") }
            monitor.updateMode()
            if (modeSeq.lastOrNull()?.second != monitor.mode) modeSeq += now to monitor.mode
            if (now - lastSig > 2_000) {
                lastSig = now
                reader.readAll().firstOrNull()?.let { s -> rsrp += s.rsrp; s.sinr?.let { sinr += it } }
            }
            delay(300)
        }
        val end = if (callEndAt > start) callEndAt else System.currentTimeMillis()
        _ui.value = _ui.value.copy(actionLabel = null)
        instruct(s(R.string.it_after_call), settings = false)
        var returnMs: Long? = null
        val changedDuring = modeSeq.any { it.second != modeBefore }
        if (changedDuring || monitor.mode != modeBefore) {
            while (System.currentTimeMillis() - end < 60_000 && !stopRequested) {
                monitor.updateMode()
                if (monitor.mode == modeBefore) { returnMs = System.currentTimeMillis() - end; break }
                delay(200)
            }
        }
        // data continuity during the call
        val sm = synchronized(samples) { samples.filter { it.t in start..end } }
        val okPct = if (sm.isEmpty()) null else sm.count { it.ok } * 100 / sm.size
        val gap = longestGap(start, end)

        val rats = voiceSeq.map { it.second }.filter { it.isNotEmpty() }
        val firstRat = voiceSeq.firstOrNull { System.currentTimeMillis() > 0 && it.second.isNotEmpty() }?.second
        val legacy = setOf("2G", "3G")
        val type = when {
            rats.contains("IWLAN") -> "VoWiFi"
            modeBefore == Mode.SA && modeSeq.any { it.second in setOf(Mode.LTE, Mode.NSA) } && rats.none { it in legacy } -> "EPS Fallback → VoLTE"
            firstRat == "NR" && rats.none { it in legacy } -> "VoNR"
            firstRat == "LTE" && rats.none { it in legacy } -> "VoLTE"
            firstRat == "LTE" && rats.any { it in legacy } -> "VoLTE → SRVCC to CS (${rats.last()})"
            firstRat in legacy && modeBefore in setOf(Mode.LTE, Mode.NSA, Mode.SA) -> "CSFB (CS voice on $firstRat) — not VoLTE"
            firstRat in legacy -> "CS voice on $firstRat — not VoLTE"
            else -> "unknown (voice RAT not reported)"
        }

        _ui.value = _ui.value.copy(askOutcome = true)
        val waitO = System.currentTimeMillis()
        while (outcome == null && System.currentTimeMillis() - waitO < 120_000 && !stopRequested) delay(200)
        _ui.value = _ui.value.copy(askOutcome = false)

        val sum = buildString {
            append("Call type: $type")
            append("\nVoice RAT sequence: ${voiceSeq.joinToString(" → ") { it.second.ifEmpty { "?" } }}")
            append("\nData mode: ${label(modeBefore)} before → ${modeSeq.joinToString(" → ") { label(it.second) }} during")
            append("\nDuration ${(end - start) / 1000} s (from dialling)")
            if (ringAt > 0) append(" · ringback after ${ringAt - start} ms")
            if (answerAt > 0) append(" · answered after ${answerAt - start} ms")
            append(" (manual taps, ±0.5 s)")
            append("\nData during call: ${okPct?.let { "$it% probes OK" } ?: "–"}, longest gap $gap ms")
            if (rsrp.isNotEmpty()) append("\nRSRP min ${rsrp.min()} / avg ${rsrp.average().toInt()}")
            if (sinr.isNotEmpty()) append(" · SINR min ${sinr.min()} / avg ${sinr.average().toInt()}")
            append(" · ${cellChanges - cellsAtStart} handover(s) during call")
            returnMs?.let { append("\nBack to ${label(modeBefore)} ${it} ms after hang-up") }
                ?: if (changedDuring) append("\nNOT back to ${label(modeBefore)} within 60 s") else Unit
            append("\nResult (tester): ${outcome ?: "not given"}")
        }
        log(sum)
        val good = (type.startsWith("VoLTE") && !type.contains("SRVCC") || type == "VoNR" || type.startsWith("EPS")) &&
                (outcome == null || outcome == s(R.string.it_outcome_ok))
        save("VOLTE_MO", good, sum, (end - start).toInt())
        finish("VoLTE MO: $type · ${outcome ?: "result not given"}")
    }

    // ---------- scenarios ----------

    private data class Transition(
        val ok: Boolean, val from: String, val to: String, val regMs: Long?, val dataMs: Long?,
        val gapMs: Long, val ip: String, val area: String
    )

    /** Waits for the tester to switch to a mode in [targets]; then measures. */
    private suspend fun waitTransition(targets: Set<String>, instruction: String, timeoutMs: Long = 180_000): Transition? {
        stopRequested = false
        instruct(instruction, settings = true)
        val from = monitor.mode
        val ipBefore = monitor.ips
        val areaBefore = monitor.cell?.area
        val t0 = System.currentTimeMillis()
        while (monitor.mode !in targets) {
            if (stopRequested) return null
            if (System.currentTimeMillis() - t0 > timeoutMs) {
                return Transition(false, from, "timeout", null, null, 0, "-", "-")
            }
            monitor.pollServiceState(); monitor.updateMode()
            delay(100)
        }
        val tDetect = System.currentTimeMillis()
        val to = monitor.mode
        instruct(s(R.string.it_measuring, label(to)), settings = false)
        var regAt: Long? = null; var dataAt: Long? = null
        while (System.currentTimeMillis() - tDetect < 30_000) {
            monitor.pollServiceState()
            if (regAt == null && monitor.ps?.state?.startsWith("registered") == true) regAt = System.currentTimeMillis()
            if (dataAt == null && lastOkAt > tDetect) dataAt = lastOkAt
            if (dataAt != null && (regAt != null || android.os.Build.VERSION.SDK_INT < 30)) break
            delay(100)
        }
        delay(3_000)                                   // let IP / area settle
        val gap = longestGap(tDetect - 20_000, (dataAt ?: System.currentTimeMillis()))
        val ipAfter = monitor.ips
        val ip = when {
            ipBefore.isEmpty() || ipAfter.isEmpty() -> "IP ?"
            ipBefore == ipAfter -> "IP kept"
            ipBefore.intersect(ipAfter.toSet()).isNotEmpty() -> "IP partly kept"
            else -> "IP CHANGED"
        }
        val areaAfter = monitor.cell?.area
        val area = if (areaBefore != areaAfter) "$areaBefore→$areaAfter" else "area same"
        return Transition(dataAt != null, from, to, regAt?.let { it - tDetect }, dataAt?.let { it - tDetect }, gap, ip, area)
    }

    private fun fmt(t: Transition) = buildString {
        append(if (t.ok) "✅ " else "❌ ")
        append("${label(t.from)} → ${if (t.to == "timeout") "timeout (no change in 3 min)" else label(t.to)}")
        if (t.to != "timeout") {
            append(" · reg ${t.regMs?.let { "${it} ms" } ?: "–"}")
            append(" · data ${t.dataMs?.let { "${it} ms" } ?: "not back in 30 s"}")
            append(" · longest gap ${t.gapMs} ms · ${t.ip} · ${t.area}")
        }
    }

    private suspend fun roundTrip(rounds: Int, legacy: Boolean) {
        val lteFamily = setOf(Mode.LTE, Mode.NSA)
        val (goSet, backSet, goText, backText) = if (legacy)
            Quad(setOf(Mode.LEGACY), lteFamily + Mode.SA, s(R.string.it_go_legacy), s(R.string.it_back_lte))
        else Quad(lteFamily, setOf(Mode.SA), s(R.string.it_go_lte), s(R.string.it_back_sa))
        val results = mutableListOf<Transition>()
        for (r in 1..rounds) {
            for ((set, text) in listOf(goSet to goText, backSet to backText)) {
                val t = waitTransition(set, s(R.string.it_round, r, rounds) + "\n" + text) ?: run {
                    summarize(results, legacy); return
                }
                results += t
                log(fmt(t))
                save(if (legacy) "IRAT_4G_2G3G" else "IRAT_5GSA_4G", t.ok, fmt(t), t.dataMs?.toInt())
                if (t.to == "timeout") { summarize(results, legacy); return }
            }
        }
        summarize(results, legacy)
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun summarize(list: List<Transition>, legacy: Boolean) {
        val done = list.filter { it.to != "timeout" }
        val okN = list.count { it.ok }
        val data = done.mapNotNull { it.dataMs }.sorted()
        val gaps = done.map { it.gapMs }.sorted()
        val ipChanged = done.count { it.ip == "IP CHANGED" }
        val sum = buildString {
            append(if (legacy) "4G⇄2G/3G" else "5G SA⇄4G").append(": ")
            append("$okN/${list.size} OK")
            if (data.isNotEmpty()) append(" · data recovery median ${data[data.size / 2]} ms, max ${data.last()} ms")
            if (gaps.isNotEmpty()) append(" · longest gap median ${gaps[gaps.size / 2]} ms, max ${gaps.last()} ms")
            append(" · IP changed in $ipChanged/${done.size}")
            if (ipChanged > 0) append(if (legacy) " (check SGSN–MME context transfer S3/Gn)" else " (check N26 / context mapping)")
        }
        finish(sum)
    }

    private suspend fun mobility() {
        stopRequested = false
        instruct(s(R.string.it_mobility), settings = false)
        val t0 = System.currentTimeMillis()
        val startCells = cellChanges
        while (!stopRequested) delay(500)
        val end = System.currentTimeMillis()
        val sm = synchronized(samples) { samples.filter { it.t >= t0 } }
        // gaps over 500 ms
        val gaps = mutableListOf<Long>()
        var lastOk = -1L; var inGap = false
        for (x in sm) {
            if (!x.ok) inGap = true
            else { if (inGap && lastOk >= 0 && x.t - lastOk > 500) gaps += x.t - lastOk; inGap = false; lastOk = x.t }
        }
        val mk = synchronized(marks) { marks.filter { it.t >= t0 } }
        val sum = "Mobility ${(end - t0) / 1000} s: ${cellChanges - startCells} cell change(s), " +
                "${mk.count { it.label.contains("→") }} mode change(s), ${gaps.size} data gap(s) >0.5 s" +
                (if (gaps.isNotEmpty()) ", longest ${gaps.max()} ms, median ${gaps.sorted()[gaps.size / 2]} ms" else "") +
                " (probe every 250 ms; note: only a fully lost probe counts as a gap)"
        log(sum)
        save("MOBILITY", true, sum)
        finish(sum)
    }

    private suspend fun callTest() {
        stopRequested = false
        instruct(s(R.string.it_call), settings = false)
        val startMode = monitor.mode
        val t0 = System.currentTimeMillis()
        callStartAt = 0; callEndAt = 0
        while (callStartAt == 0L) {
            if (stopRequested || System.currentTimeMillis() - t0 > 300_000) { finish(null); return }
            delay(200)
        }
        val modeAtCall = monitor.mode
        instruct(s(R.string.it_in_call), settings = false)
        var fallbackAt = 0L; var fallbackTo: String? = null
        while (callEndAt <= callStartAt) {
            if (stopRequested) break
            if (fallbackAt == 0L && monitor.mode != modeAtCall) { fallbackAt = System.currentTimeMillis(); fallbackTo = monitor.mode }
            delay(100)
        }
        val endAt = if (callEndAt > callStartAt) callEndAt else System.currentTimeMillis()
        instruct(s(R.string.it_after_call), settings = false)
        var returnAt = 0L
        while (System.currentTimeMillis() - endAt < 120_000 && !stopRequested) {
            if (fallbackAt != 0L && monitor.mode == modeAtCall) { returnAt = System.currentTimeMillis(); break }
            if (fallbackAt == 0L) break
            delay(200)
        }
        val kind = when {
            fallbackAt == 0L -> "no mode change during the call (VoLTE/VoNR in place, or no fallback)"
            modeAtCall == Mode.SA && fallbackTo in setOf(Mode.LTE, Mode.NSA) -> "EPS Fallback"
            modeAtCall in setOf(Mode.LTE, Mode.NSA, Mode.SA) && fallbackTo == Mode.LEGACY && fallbackAt - callStartAt < 15_000 -> "CSFB"
            fallbackTo == Mode.LEGACY -> "SRVCC (mid-call)"
            else -> "mode change ${label(modeAtCall)}→${label(fallbackTo)}"
        }
        val sum = buildString {
            append("Call on ${label(modeAtCall)}: $kind")
            if (fallbackAt != 0L) append(" · fallback ${fallbackAt - callStartAt} ms after call start → ${label(fallbackTo)}")
            append(" · call ${(endAt - callStartAt) / 1000} s")
            if (fallbackAt != 0L) append(if (returnAt != 0L) " · back to ${label(modeAtCall)} ${returnAt - endAt} ms after hang-up" else " · NOT back to ${label(modeAtCall)} within 120 s")
            if (startMode != modeAtCall) append(" · (mode before test ${label(startMode)})")
        }
        log(sum)
        save("CALL_FALLBACK", fallbackAt == 0L || returnAt != 0L, sum)
        finish(sum)
    }

    /** Idle -> connected: first DNS query after [idleSec] of silence vs. warm queries right after. */
    private suspend fun serviceRequest(rounds: Int, idleSec: Int) {
        probeJob?.cancel()                                 // the probe would keep the radio connected
        val net = monitor.network ?: return finish(null)
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val dns = cm?.getLinkProperties(net)?.dnsServers.orEmpty()
        if (dns.isEmpty()) { log("No DNS server in PDU session"); finish(null); return }
        val st = ServiceTests(ctx)
        val est = mutableListOf<Int>()
        for (r in 1..rounds) {
            if (stopRequested) break
            for (left in idleSec downTo 1) {
                if (stopRequested) break
                instruct(s(R.string.it_sr_wait, r, rounds, left), settings = false)
                status(label(monitor.mode))
                delay(1_000)
            }
            if (stopRequested) break
            val (cold, warm) = withContext(Dispatchers.IO) {
                val c = st.dnsQuery(net, dns, "google.com", 1)?.first
                val w = (1..3).mapNotNull { st.dnsQuery(net, dns, "google.com", 1)?.first }.sorted()
                c to w.getOrNull(w.size / 2)
            }
            val line = if (cold == null || warm == null) "Round $r: query failed"
            else {
                est += (cold - warm).coerceAtLeast(0)
                "Round $r (${label(monitor.mode)}): first packet $cold ms, warm $warm ms → idle→connected ≈ ${cold - warm} ms"
            }
            log(line)
            save("SERVICE_REQUEST", cold != null, line, cold)
        }
        val sorted = est.sorted()
        finish(if (sorted.isEmpty()) null else
            "Idle→connected (RRC setup + Service Request) estimate over ${sorted.size} round(s): median ${sorted[sorted.size / 2]} ms, max ${sorted.last()} ms, after ${idleSec} s idle. Other apps' traffic can keep the radio connected and make it look faster.")
    }
}
