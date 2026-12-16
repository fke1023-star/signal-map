package app.signalmap

import android.annotation.SuppressLint
import android.content.Context
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellSignalStrengthNr
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** One reading for one operator (one SIM) at one moment. */
data class SignalSample(
    val mcc: String,
    val mnc: String,
    val operatorName: String?,
    val rat: String,        // "LTE" or "NR"
    val rsrp: Int,          // dBm
    val rsrq: Int?,         // dB
    val sinr: Int?,         // dB
    val mode: String? = null // for NR: "SA" or "NSA"
)

/**
 * Reads LTE / 5G NR signal for every active SIM.
 * Uses the registered (serving) cell. On 5G NSA networks the phone is registered on LTE
 * and the NR leg shows up as an extra NR cell; we report both, so NSA areas get a 5G reading too.
 */
class SignalReader(private val context: Context) {

    private val executor = Executors.newSingleThreadExecutor()

    @SuppressLint("MissingPermission")
    suspend fun readAll(): List<SignalSample> {
        val baseTm = context.getSystemService(TelephonyManager::class.java) ?: return emptyList()
        val subs = try {
            context.getSystemService(SubscriptionManager::class.java)
                ?.activeSubscriptionInfoList.orEmpty()
        } catch (e: SecurityException) {
            emptyList()
        }

        val managers = if (subs.isEmpty()) {
            listOf(baseTm to baseTm.networkOperatorName)
        } else {
            subs.map { baseTm.createForSubscriptionId(it.subscriptionId) to it.carrierName?.toString() }
        }

        val out = mutableListOf<SignalSample>()
        for ((tm, simName) in managers) {
            val cells = freshCellInfo(tm)
            // Serving operator of this SIM (may differ from the SIM's home operator when roaming).
            val netOp = tm.networkOperator.orEmpty()
            val netMcc = netOp.take(3).takeIf { it.length == 3 }
            val netMnc = netOp.drop(3).takeIf { it.length in 2..3 }
            val name = tm.networkOperatorName?.takeIf { it.isNotBlank() } ?: simName

            out += cells.mapNotNull { toSample(it, netMcc, netMnc, name) }
        }
        // De-duplicate (both SIMs may see the same cell on the same operator).
        return out.distinctBy { listOf(it.mcc, it.mnc, it.rat) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun freshCellInfo(tm: TelephonyManager): List<CellInfo> {
        val fresh = withTimeoutOrNull(4000) {
            suspendCancellableCoroutine<List<CellInfo>> { cont ->
                try {
                    tm.requestCellInfoUpdate(executor, object : TelephonyManager.CellInfoCallback() {
                        override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                            if (cont.isActive) cont.resume(cellInfo)
                        }
                        override fun onError(errorCode: Int, detail: Throwable?) {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                    })
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume(emptyList())
                }
            }
        }
        if (!fresh.isNullOrEmpty()) return fresh
        return try { tm.allCellInfo.orEmpty() } catch (e: SecurityException) { emptyList() }
    }

    private fun toSample(c: CellInfo, netMcc: String?, netMnc: String?, name: String?): SignalSample? {
        val u = CellInfo.UNAVAILABLE
        return when (c) {
            is CellInfoLte -> {
                if (!c.isRegistered) return null
                val s = c.cellSignalStrength
                val rsrp = s.rsrp.takeIf { it != u && it in -156..-31 } ?: return null
                val mcc = c.cellIdentity.mccString ?: netMcc ?: return null
                val mnc = c.cellIdentity.mncString ?: netMnc ?: return null
                SignalSample(
                    mcc, mnc, name, "LTE", rsrp,
                    s.rsrq.takeIf { it != u && it in -43..20 },
                    s.rssnr.takeIf { it != u && it in -23..40 }
                )
            }
            is CellInfoNr -> {
                val s = c.cellSignalStrength as? CellSignalStrengthNr ?: return null
                val rsrp = s.ssRsrp.takeIf { it != u && it in -156..-31 } ?: return null
                val id = c.cellIdentity as? CellIdentityNr
                // NSA NR legs often have no MCC/MNC; they belong to the serving operator.
                val mcc = id?.mccString ?: netMcc ?: return null
                val mnc = id?.mncString ?: netMnc ?: return null
                if (!c.isRegistered && (mcc != netMcc || mnc != netMnc)) return null
                SignalSample(
                    mcc, mnc, name, "NR", rsrp,
                    s.ssRsrq.takeIf { it != u && it in -43..20 },
                    s.ssSinr.takeIf { it != u && it in -23..40 }
                )
            }
            else -> null
        }
    }
}
