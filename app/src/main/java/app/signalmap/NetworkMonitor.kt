package app.signalmap

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.telephony.CellIdentity
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.NetworkRegistrationInfo
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Radio mode of the data SIM, as the core network sees it. */
object Mode {
    const val SA = "SA"        // registered on 5GC over NR
    const val NSA = "NSA"      // EPC, LTE anchor + NR leg (EN-DC)
    const val LTE = "LTE"
    const val LEGACY = "2G/3G"
    const val NONE = "NONE"    // no service
}

data class ProbeResult(val ok: Boolean, val ms: Int, val error: String?)

/** What the phone can see of the PDU session / PDN connection. */
data class PduInfo(
    val iface: String?,
    val ipv4: List<String>,
    val ipv6: List<String>,
    val mtu: Int,
    val dns: List<String>
) {
    val stack get() = when {
        ipv4.isNotEmpty() && ipv6.isNotEmpty() -> "IPv4v6"
        ipv6.isNotEmpty() -> "IPv6"
        ipv4.isNotEmpty() -> "IPv4"
        else -> "–"
    }
    /** Private / shared address on the phone means the operator does NAT (CGNAT) for IPv4. */
    val cgnat get() = ipv4.any {
        it.startsWith("10.") || it.startsWith("192.168.") ||
                Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(it) ||
                Regex("^100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\.").containsMatchIn(it)
    }
    /** Short fingerprint: a change means a new/modified PDU session worth logging. */
    val signature get() = "$stack|mtu=$mtu|dns=${dns.sorted()}"
}

data class Egress(val ip: String, val org: String?, val city: String?, val country: String?)

/** Registration of one domain (CS or PS) as Android reports it (Android 11+). */
data class RegState(val domain: String, val state: String, val rat: String, val services: String = "") {
    override fun toString() = "$domain $state${if (rat.isNotEmpty()) " ($rat)" else ""}"
}

/** Serving cell; [area] is TAC (4G/5G) or LAC (2G/3G): a change there means TAU / RAU / LAU. */
data class ServingCell(val desc: String, val area: String?)

fun ratName(t: Int): String = when (t) {
    TelephonyManager.NETWORK_TYPE_NR -> "NR"
    TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
    TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
    TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "3G"
    TelephonyManager.NETWORK_TYPE_GSM, TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE -> "2G"
    TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
    TelephonyManager.NETWORK_TYPE_UNKNOWN -> ""
    else -> "type$t"
}

private fun ok(v: Int) = v != Int.MAX_VALUE && v != android.telephony.CellInfo.UNAVAILABLE
private fun okL(v: Long) = v != Long.MAX_VALUE && v != android.telephony.CellInfo.UNAVAILABLE_LONG

fun describeCell(c: CellIdentity?): ServingCell? = when (c) {
    is CellIdentityNr -> ServingCell(
        "NR TAC ${c.tac.takeIf(::ok) ?: "?"} NCI ${c.nci.takeIf(::okL) ?: "?"} PCI ${c.pci.takeIf(::ok) ?: "?"} ARFCN ${c.nrarfcn.takeIf(::ok) ?: "?"}",
        c.tac.takeIf(::ok)?.let { "TAC $it" })
    is CellIdentityLte -> ServingCell(
        "LTE TAC ${c.tac.takeIf(::ok) ?: "?"} CI ${c.ci.takeIf(::ok) ?: "?"} PCI ${c.pci.takeIf(::ok) ?: "?"} EARFCN ${c.earfcn.takeIf(::ok) ?: "?"}",
        c.tac.takeIf(::ok)?.let { "TAC $it" })
    is CellIdentityWcdma -> ServingCell(
        "3G LAC ${c.lac.takeIf(::ok) ?: "?"} CID ${c.cid.takeIf(::ok) ?: "?"} PSC ${c.psc.takeIf(::ok) ?: "?"} UARFCN ${c.uarfcn.takeIf(::ok) ?: "?"}",
        c.lac.takeIf(::ok)?.let { "LAC $it" })
    is CellIdentityGsm -> ServingCell(
        "2G LAC ${c.lac.takeIf(::ok) ?: "?"} CID ${c.cid.takeIf(::ok) ?: "?"} ARFCN ${c.arfcn.takeIf(::ok) ?: "?"}",
        c.lac.takeIf(::ok)?.let { "LAC $it" })
    else -> null
}

/**
 * Watches the DATA SIM: service state, SA/NSA/LTE mode, the mobile-data network (held open even
 * when Wi-Fi is on, so probes always go over mobile data) and its link properties.
 */
class NetworkMonitor(private val context: Context) {

    interface Listener {
        fun onModeChanged(from: String, to: String)
        fun onServiceChanged(inService: Boolean)
        fun onPduChanged(info: PduInfo)
        fun onRegChanged(old: RegState?, new: RegState) {}
        fun onCellChanged(old: ServingCell?, new: ServingCell) {}
        fun onIpChanged(old: List<String>, new: List<String>) {}
        fun onCallState(state: Int) {}
    }

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()
    private var listener: Listener? = null
    private var phoneListener: PhoneStateListener? = null
    private var tm: TelephonyManager? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile var network: Network? = null; private set
    @Volatile var mode: String = Mode.NONE; private set
    @Volatile var inService: Boolean = true; private set
    @Volatile private var nrOverride = false
    @Volatile private var lastPduSig: String? = null
    @Volatile var cs: RegState? = null; private set
    @Volatile var ps: RegState? = null; private set
    @Volatile var cell: ServingCell? = null; private set
    @Volatile var ips: List<String> = emptyList(); private set
    @Volatile var callState: Int = TelephonyManager.CALL_STATE_IDLE; private set

    private fun onRegistration(ss: ServiceState) {
        if (Build.VERSION.SDK_INT < 30) return
        for (nri in ss.networkRegistrationInfoList) {
            if (nri.transportType != 1 /* WWAN */) continue
            val domain = when (nri.domain) {
                NetworkRegistrationInfo.DOMAIN_CS -> "CS"
                NetworkRegistrationInfo.DOMAIN_PS -> "PS"
                else -> continue
            }
            val state = when {
                nri.isRegistered && nri.isRoaming -> "registered-roaming"
                nri.isRegistered -> "registered"
                nri.isSearching -> "searching"
                else -> "not-registered/denied"
            }
            val svc = nri.availableServices.joinToString("+") {
                when (it) { 1 -> "VOICE"; 2 -> "DATA"; 3 -> "SMS"; 4 -> "VIDEO"; 5 -> "EMERGENCY"; 6 -> "MMS"; else -> "S$it" }
            }
            val r = RegState(domain, state, ratName(nri.accessNetworkTechnology), svc)
            val old = if (domain == "CS") cs else ps
            if (r != old) {
                if (domain == "CS") cs = r else ps = r
                listener?.onRegChanged(old, r)
            }
            if (domain == "PS" && nri.isRegistered) describeCell(nri.cellIdentity)?.let { setCell(it) }
        }
    }

    private fun setCell(c: ServingCell) {
        val old = cell
        if (c.desc != old?.desc) {
            cell = c
            listener?.onCellChanged(old, c)
        }
    }

    /** Whether an IMS PDN/PDU session is visible to this app (Android usually hides it from normal apps). */
    fun imsVisible(): Boolean? = try {
        @Suppress("DEPRECATION")
        val nets = cm?.allNetworks ?: emptyArray()
        nets.any { n -> cm?.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_IMS) == true }
    } catch (e: Exception) { null }

    @SuppressLint("MissingPermission")
    fun voiceRat(): String = try { ratName(tm?.voiceNetworkType ?: 0) } catch (e: SecurityException) { "" }

    /** Polled every tick too, in case no ServiceState callback came. */
    @SuppressLint("MissingPermission")
    fun pollServiceState() {
        try { tm?.serviceState?.let { onRegistration(it) } } catch (e: SecurityException) { }
    }

    private var http: OkHttpClient? = null

    @SuppressLint("MissingPermission")
    fun start(l: Listener?) {
        listener = l
        val base = context.getSystemService(TelephonyManager::class.java)
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        tm = if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) base.createForSubscriptionId(subId) else base
        mode = computeMode()

        @Suppress("DEPRECATION")
        val pl = object : PhoneStateListener(executor) {
            @Deprecated("Deprecated in Java")
            override fun onServiceStateChanged(ss: ServiceState) {
                val now = ss.state == ServiceState.STATE_IN_SERVICE
                if (now != inService) {
                    inService = now
                    listener?.onServiceChanged(now)
                }
                onRegistration(ss)
                updateMode()
            }

            @Deprecated("Deprecated in Java")
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                if (state != callState) {
                    callState = state
                    listener?.onCallState(state)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                val o = info.overrideNetworkType
                nrOverride = o == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ||
                        o == 4 /* NR_NSA_MMWAVE / NR_ADVANCED */
                updateMode()
            }
        }
        var events = PhoneStateListener.LISTEN_SERVICE_STATE or PhoneStateListener.LISTEN_CALL_STATE
        if (Build.VERSION.SDK_INT >= 30) events = events or PhoneStateListener.LISTEN_DISPLAY_INFO_CHANGED
        try {
            @Suppress("DEPRECATION")
            tm?.listen(pl, events)
            phoneListener = pl
        } catch (e: SecurityException) { /* READ_PHONE_STATE missing: mode falls back to polling */ }

        // Hold the mobile-data network.
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) {
                network = n
                http = buildClient(n)
                cm?.getLinkProperties(n)?.let { onLink(it) }
            }
            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) = onLink(lp)
            override fun onLost(n: Network) {
                if (network == n) { network = null; http = null }
            }
        }
        try {
            cm?.requestNetwork(req, cb)
            netCallback = cb
        } catch (e: Exception) { }
    }

    fun stop() {
        @Suppress("DEPRECATION")
        phoneListener?.let { tm?.listen(it, PhoneStateListener.LISTEN_NONE) }
        phoneListener = null
        netCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        netCallback = null
        network = null
        http = null
        listener = null
    }

    private fun onLink(lp: LinkProperties) {
        val info = pduOf(lp)
        val now = (info.ipv4 + info.ipv6).sorted()
        if (now != ips) {
            val old = ips
            ips = now
            if (old.isNotEmpty() || now.isNotEmpty()) listener?.onIpChanged(old, now)
        }
        if (info.signature != lastPduSig) {
            lastPduSig = info.signature
            listener?.onPduChanged(info)
        }
    }

    fun pdu(): PduInfo? = network?.let { cm?.getLinkProperties(it) }?.let { pduOf(it) }

    private fun pduOf(lp: LinkProperties) = PduInfo(
        iface = lp.interfaceName,
        ipv4 = lp.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress },
        ipv6 = lp.linkAddresses.map { it.address }.filterIsInstance<Inet6Address>()
            .filter { !it.isLinkLocalAddress }.mapNotNull { it.hostAddress?.substringBefore('%') },
        mtu = if (Build.VERSION.SDK_INT >= 29) lp.mtu else 0,
        dns = lp.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }
    )

    /** Called every tick as well, so mode stays right even if a callback is missed. */
    fun updateMode() {
        val new = computeMode()
        val old = mode
        if (new != old) {
            mode = new
            listener?.onModeChanged(old, new)
        }
    }

    @SuppressLint("MissingPermission")
    private fun computeMode(): String {
        if (!inService) return Mode.NONE
        var t = try { tm?.dataNetworkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN }
        catch (e: SecurityException) { TelephonyManager.NETWORK_TYPE_UNKNOWN }
        if (t == TelephonyManager.NETWORK_TYPE_UNKNOWN) {
            // Mobile data switched off: fall back to the voice registration.
            t = try { tm?.voiceNetworkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN }
            catch (e: SecurityException) { TelephonyManager.NETWORK_TYPE_UNKNOWN }
        }
        return when (t) {
            TelephonyManager.NETWORK_TYPE_NR -> Mode.SA
            TelephonyManager.NETWORK_TYPE_LTE -> if (nrOverride) Mode.NSA else Mode.LTE
            TelephonyManager.NETWORK_TYPE_UNKNOWN -> Mode.NONE
            else -> Mode.LEGACY
        }
    }

    private fun buildClient(n: Network) = OkHttpClient.Builder()
        .socketFactory(n.socketFactory)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = n.getAllByName(hostname).toList()
        })
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** Tiny HTTP probe over mobile data (Google's connectivity check, ~200 bytes). */
    suspend fun probe(): ProbeResult = withContext(Dispatchers.IO) {
        val c = http ?: return@withContext ProbeResult(false, -1, "no mobile data network")
        val t0 = System.nanoTime()
        try {
            c.newCall(Request.Builder().url("http://connectivitycheck.gstatic.com/generate_204").build())
                .execute().use { resp ->
                    val ms = ((System.nanoTime() - t0) / 1_000_000).toInt()
                    if (resp.code == 204) ProbeResult(true, ms, null)
                    else ProbeResult(false, ms, "HTTP ${resp.code}")   // e.g. captive portal / blocked
                }
        } catch (e: Exception) {
            ProbeResult(false, ((System.nanoTime() - t0) / 1_000_000).toInt(), e.javaClass.simpleName)
        }
    }

    /** Public IP the core network breaks out to (UPF/PGW egress), via Cloudflare. */
    suspend fun egress(): Egress? = withContext(Dispatchers.IO) {
        val c = http ?: return@withContext null
        try {
            c.newCall(Request.Builder().url("https://speed.cloudflare.com/meta").build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val o = JSONObject(resp.body?.string() ?: return@use null)
                Egress(
                    o.optString("clientIp"),
                    o.optString("asOrganization").takeIf { it.isNotBlank() },
                    o.optString("city").takeIf { it.isNotBlank() },
                    o.optString("country").takeIf { it.isNotBlank() }
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    /** One-off snapshot for the details screen (works without the recorder running). */
    data class Snapshot(
        val mode: String, val inService: Boolean, val probe: ProbeResult,
        val pdu: PduInfo?, val egress: Egress?,
        val cs: RegState? = null, val ps: RegState? = null, val cell: ServingCell? = null
    )

    suspend fun snapshot(): Snapshot {
        start(null)
        withTimeoutOrNull(8_000L) { while (network == null) delay(200) }
        delay(500)
        pollServiceState()
        updateMode()
        val p = probe()
        val pdu = pdu()
        val e = egress()
        val snap = Snapshot(mode, inService, p, pdu, e, cs, ps, cell)
        stop()
        return snap
    }
}
