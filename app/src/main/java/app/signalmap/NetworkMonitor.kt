package app.signalmap

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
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

/**
 * Watches the DATA SIM: service state, SA/NSA/LTE mode, the mobile-data network (held open even
 * when Wi-Fi is on, so probes always go over mobile data) and its link properties.
 */
class NetworkMonitor(private val context: Context) {

    interface Listener {
        fun onModeChanged(from: String, to: String)
        fun onServiceChanged(inService: Boolean)
        fun onPduChanged(info: PduInfo)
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
                updateMode()
            }

            @Deprecated("Deprecated in Java")
            override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                val o = info.overrideNetworkType
                nrOverride = o == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ||
                        o == 4 /* NR_NSA_MMWAVE / NR_ADVANCED */
                updateMode()
            }
        }
        var events = PhoneStateListener.LISTEN_SERVICE_STATE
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
        val pdu: PduInfo?, val egress: Egress?
    )

    suspend fun snapshot(): Snapshot {
        start(null)
        withTimeoutOrNull(8_000L) { while (network == null) delay(200) }
        delay(500)
        updateMode()
        val p = probe()
        val pdu = pdu()
        val e = egress()
        val snap = Snapshot(mode, inService, p, pdu, e)
        stop()
        return snap
    }
}
