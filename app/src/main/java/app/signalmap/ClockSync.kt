package app.signalmap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Aligns the phone clock with network time (SNTP), so the phone's timeline can be matched
 * against MME / AMF / SMF signalling traces. All timeline stamps use [now].
 */
object ClockSync {
    data class Result(val offsetMs: Long, val rttMs: Long, val server: String, val at: Long)

    private val _last = MutableStateFlow<Result?>(null)
    val last: StateFlow<Result?> = _last

    /** Corrected "network" time in ms since epoch. */
    fun now(): Long = System.currentTimeMillis() + (_last.value?.offsetMs ?: 0L)

    val synced get() = _last.value != null

    suspend fun sync(): Result? = withContext(Dispatchers.IO) {
        for (host in listOf("time.google.com", "pool.ntp.org", "time.cloudflare.com")) {
            val best = (1..3).mapNotNull { query(host) }.minByOrNull { it.rttMs }   // lowest RTT = most accurate
            if (best != null) { _last.value = best; return@withContext best }
        }
        null
    }

    private fun query(host: String): Result? {
        val sock = DatagramSocket()
        return try {
            sock.soTimeout = 3_000
            val addr = InetAddress.getByName(host)
            val buf = ByteArray(48)
            buf[0] = 0x23                                    // LI=0, VN=4, Mode=3 (client)
            val t1 = System.currentTimeMillis()
            sock.send(DatagramPacket(buf, buf.size, addr, 123))
            val resp = DatagramPacket(ByteArray(48), 48)
            sock.receive(resp)
            val t4 = System.currentTimeMillis()
            val d = resp.data
            val t2 = ntpToMs(d, 32)                          // server receive
            val t3 = ntpToMs(d, 40)                          // server transmit
            val offset = ((t2 - t1) + (t3 - t4)) / 2
            val rtt = (t4 - t1) - (t3 - t2)
            Result(offset, rtt, host, t4)
        } catch (e: Exception) {
            null
        } finally {
            sock.close()
        }
    }

    private fun ntpToMs(b: ByteArray, off: Int): Long {
        fun u32(i: Int) = ((b[i].toLong() and 0xFF) shl 24) or ((b[i + 1].toLong() and 0xFF) shl 16) or
                ((b[i + 2].toLong() and 0xFF) shl 8) or (b[i + 3].toLong() and 0xFF)
        val sec = u32(off) - 2_208_988_800L
        val frac = u32(off + 4)
        return sec * 1000 + (frac * 1000 shr 32)
    }
}
