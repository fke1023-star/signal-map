package app.signalmap

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.random.Random

/** Result of one speed test. */
data class SpeedResult(
    val pingMs: Int,
    val downMbps: Double,
    val upMbps: Double,
    val dataUsedMb: Double
)

/**
 * Speed test over MOBILE DATA (forced, even when Wi-Fi is on) against Cloudflare's public
 * speed-test endpoints (speed.cloudflare.com), which need no account or key.
 *  - latency: median of several tiny HTTP requests
 *  - download / upload: 4 / 3 parallel streams for ~8 s each, first 1.5 s ignored (TCP ramp-up)
 */
class SpeedTest(private val context: Context) {

    enum class Phase { CONNECTING, PING, DOWNLOAD, UPLOAD }

    class NoMobileDataException : Exception()

    companion object {
        private const val BASE = "https://speed.cloudflare.com"
        private const val TEST_MS = 8_000L
        private const val WARMUP_MS = 1_500L
        private const val MAX_DOWN_BYTES = 250L * 1024 * 1024   // safety caps on data use
        private const val MAX_UP_BYTES = 100L * 1024 * 1024
    }

    private val calls = Collections.synchronizedList(mutableListOf<Call>())

    /** [progress] gets the phase and the live value (ms for ping, Mbps otherwise). */
    suspend fun run(progress: (Phase, Double) -> Unit): SpeedResult = withContext(Dispatchers.IO) {
        progress(Phase.CONNECTING, 0.0)
        val network = cellularNetwork() ?: throw NoMobileDataException()
        val http = OkHttpClient.Builder()
            .socketFactory(network.socketFactory)
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            })
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
        try {
            val ping = ping(http, progress)
            val (down, downBytes) = download(http, progress)
            val (up, upBytes) = upload(http, progress)
            SpeedResult(ping, down, up, (downBytes + upBytes) / 1_048_576.0)
        } finally {
            cancelAll()
            release()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    fun cancelAll() {
        synchronized(calls) { calls.forEach { it.cancel() }; calls.clear() }
    }

    /** Asks Android for the mobile-data network, so the test never runs over Wi-Fi. */
    private suspend fun cellularNetwork(): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        var cb: ConnectivityManager.NetworkCallback? = null
        val net = withTimeoutOrNull(10_000L) {
            suspendCancellableCoroutine<Network> { cont ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) cont.resume(network)
                    }
                }
                cb = callback
                cm.requestNetwork(req, callback)
            }
        }
        // Keep the request alive until the test ends would be ideal; the network stays usable
        // for the few seconds we need, and releasing avoids leaking the callback.
        if (net == null) cb?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        else heldCallback = cb
        return net
    }

    private var heldCallback: ConnectivityManager.NetworkCallback? = null

    fun release() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        heldCallback?.let { runCatching { cm?.unregisterNetworkCallback(it) } }
        heldCallback = null
    }

    private fun exec(http: OkHttpClient, req: Request): okhttp3.Response {
        val call = http.newCall(req)
        calls += call
        return call.execute()
    }

    private suspend fun ping(http: OkHttpClient, progress: (Phase, Double) -> Unit): Int {
        val times = mutableListOf<Long>()
        repeat(8) { i ->
            val t0 = System.nanoTime()
            exec(http, Request.Builder().url("$BASE/__down?bytes=0").build()).use { it.body?.bytes() }
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (i > 0) {            // first request includes DNS + TLS handshake
                times += ms
                progress(Phase.PING, times.sorted()[times.size / 2].toDouble())
            }
        }
        return times.sorted()[times.size / 2].toInt()
    }

    private suspend fun download(http: OkHttpClient, progress: (Phase, Double) -> Unit): Pair<Double, Long> =
        measure(Phase.DOWNLOAD, progress, streams = 4, maxBytes = MAX_DOWN_BYTES) { counter, stop ->
            val buf = ByteArray(64 * 1024)
            while (!stop()) {
                try {
                    val req = Request.Builder().url("$BASE/__down?bytes=25000000").build()
                    exec(http, req).use { resp ->
                        val input = resp.body?.byteStream() ?: return@use
                        while (!stop()) {
                            val n = input.read(buf)
                            if (n < 0) break
                            counter.addAndGet(n.toLong())
                        }
                    }
                } catch (e: IOException) {
                    if (stop()) break else throw e
                }
            }
        }

    private suspend fun upload(http: OkHttpClient, progress: (Phase, Double) -> Unit): Pair<Double, Long> =
        measure(Phase.UPLOAD, progress, streams = 3, maxBytes = MAX_UP_BYTES) { counter, stop ->
            val chunk = Random.nextBytes(64 * 1024)
            val body = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength() = 10L * 1024 * 1024
                override fun writeTo(sink: BufferedSink) {
                    var left = contentLength()
                    while (left > 0) {
                        if (stop()) throw IOException("time up")
                        val n = minOf(left, chunk.size.toLong()).toInt()
                        sink.write(chunk, 0, n)
                        sink.flush()
                        counter.addAndGet(n.toLong())
                        left -= n
                    }
                }
            }
            while (!stop()) {
                try {
                    exec(http, Request.Builder().url("$BASE/__up").post(body).build()).use { it.body?.bytes() }
                } catch (e: IOException) {
                    if (stop()) break else throw e
                }
            }
        }

    /** Runs [streams] workers for TEST_MS, reports live Mbps, returns (Mbps after warm-up, total bytes). */
    private suspend fun measure(
        phase: Phase,
        progress: (Phase, Double) -> Unit,
        streams: Int,
        maxBytes: Long,
        worker: suspend (AtomicLong, () -> Boolean) -> Unit
    ): Pair<Double, Long> = coroutineScope {
        val counter = AtomicLong()
        val start = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - start) / 1_000_000
        val stop = { elapsedMs() >= TEST_MS || counter.get() >= maxBytes }

        var warmBytes = -1L
        var warmAt = 0L
        val ticker = launch {
            var lastBytes = 0L
            var lastT = 0L
            while (isActive && !stop()) {
                delay(250)
                val t = elapsedMs()
                val bytes = counter.get()
                if (warmBytes < 0 && t >= WARMUP_MS) { warmBytes = bytes; warmAt = t }
                val mbps = (bytes - lastBytes) * 8.0 / ((t - lastT).coerceAtLeast(1) * 1000.0)
                progress(phase, mbps)
                lastBytes = bytes; lastT = t
            }
        }
        val jobs = (1..streams).map { async(Dispatchers.IO) { runCatching { worker(counter, stop) } } }
        val results = jobs.awaitAll()
        ticker.cancel()
        cancelAll()

        val total = counter.get()
        val endT = elapsedMs()
        if (total == 0L) results.firstOrNull { it.isFailure }?.exceptionOrNull()?.let { throw it }
        val mbps = if (warmBytes >= 0 && endT > warmAt)
            (total - warmBytes) * 8.0 / ((endT - warmAt) * 1000.0)
        else total * 8.0 / (endT.coerceAtLeast(1) * 1000.0)
        progress(phase, mbps)
        mbps to total
    }
}
