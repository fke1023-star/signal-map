package app.signalmap

import android.content.Context
import android.net.Network
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Servers used by the service tests (editable in the app). */
data class ServiceConfig(
    // Plain-HTTP test site that never redirects to HTTPS.
    val httpUrl: String = "http://httpforever.com/",
    // One or more HTTPS pages, comma separated: each is tested on its own.
    val httpsUrl: String = "https://www.google.com/,https://x.com/",
    val downloadUrl: String = "https://speed.cloudflare.com/__down?bytes=100000000",
    val ftpHost: String = "speedtest.tele2.net",
    val ftpUser: String = "anonymous",
    val ftpPass: String = "anonymous",
    val ftpFile: String = "/100MB.zip",
    val ftpUploadDir: String = "/upload/",
    val sftpHost: String = "test.rebex.net",
    val sftpPort: Int = 22,
    val sftpUser: String = "demo",
    val sftpPass: String = "password",
    val sftpFile: String = "/pub/example/readme.txt",
    val dnsDomains: String = "google.com,youtube.com,facebook.com,wikipedia.org,cloudflare.com"
) {
    companion object {
        private const val PREFS = "service_tests"
        fun load(ctx: Context): ServiceConfig {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = ServiceConfig()
            return ServiceConfig(
                // Old defaults (example.com / wikipedia.org) move to the new ones.
                p.getString("httpUrl", d.httpUrl)!!.let { if (it == "http://www.example.com/") d.httpUrl else it },
                p.getString("httpsUrl", d.httpsUrl)!!.let { if (it == "https://www.wikipedia.org/") d.httpsUrl else it },
                p.getString("downloadUrl", d.downloadUrl)!!,
                p.getString("ftpHost", d.ftpHost)!!, p.getString("ftpUser", d.ftpUser)!!,
                p.getString("ftpPass", d.ftpPass)!!, p.getString("ftpFile", d.ftpFile)!!,
                p.getString("ftpUploadDir", d.ftpUploadDir)!!,
                p.getString("sftpHost", d.sftpHost)!!, p.getInt("sftpPort", d.sftpPort),
                p.getString("sftpUser", d.sftpUser)!!, p.getString("sftpPass", d.sftpPass)!!,
                p.getString("sftpFile", d.sftpFile)!!,
                p.getString("dnsDomains", d.dnsDomains)!!
            )
        }
        fun save(ctx: Context, c: ServiceConfig) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("httpUrl", c.httpUrl).putString("httpsUrl", c.httpsUrl)
                .putString("downloadUrl", c.downloadUrl)
                .putString("ftpHost", c.ftpHost).putString("ftpUser", c.ftpUser)
                .putString("ftpPass", c.ftpPass).putString("ftpFile", c.ftpFile)
                .putString("ftpUploadDir", c.ftpUploadDir)
                .putString("sftpHost", c.sftpHost).putInt("sftpPort", c.sftpPort)
                .putString("sftpUser", c.sftpUser).putString("sftpPass", c.sftpPass)
                .putString("sftpFile", c.sftpFile)
                .putString("dnsDomains", c.dnsDomains)
                .apply()
        }
    }
}

/** Result of one service test. Times in ms, speed in Mbps; null = not applicable. */
data class ServiceResult(
    val test: String,          // DNS, HTTP, HTTPS, HTTP_DL, FTP_DL, FTP_UL, SFTP
    val ok: Boolean,
    val error: String? = null,
    val dnsMs: Int? = null,
    val connectMs: Int? = null,   // TCP (or FTP/SSH connect + login)
    val tlsMs: Int? = null,
    val ttfbMs: Int? = null,      // request sent -> first byte (HTTP), or login -> first data byte
    val totalMs: Int? = null,
    val bytes: Long? = null,
    val mbps: Double? = null,
    val protocol: String? = null,
    val detail: String? = null
)

/**
 * Common data-service tests, like a drive-test tool's: web page (HTTP/HTTPS), single-stream file
 * download, FTP download/upload and SFTP. Everything is forced over MOBILE DATA.
 */
class ServiceTests(private val context: Context) {

    companion object {
        const val TRANSFER_MS = 10_000L                    // max time per transfer test
        const val MAX_UPLOAD_BYTES = 30L * 1024 * 1024
    }

    @Volatile private var cancelled = false
    fun cancel() { cancelled = true }

    suspend fun runAll(cfg: ServiceConfig, onResult: (ServiceResult) -> Unit) = withContext(Dispatchers.IO) {
        cancelled = false
        val mon = NetworkMonitor(context)
        mon.start(null)
        try {
            withTimeoutOrNull(10_000L) { while (mon.network == null) delay(200) }
            val net = mon.network
            if (net == null) {
                onResult(ServiceResult("ALL", false, "no mobile data"))
                return@withContext
            }
            val tests: List<Pair<String, () -> ServiceResult>> = listOf(
                "DNS" to { dnsTest(net, cfg) },
                "HTTP" to { web(net, "HTTP", cfg.httpUrl) },
            ) + cfg.httpsUrl.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }.map { u ->
                "HTTPS" to { web(net, "HTTPS", u) }
            } + listOf<Pair<String, () -> ServiceResult>>(
                "HTTP_DL" to { httpDownload(net, cfg.downloadUrl) },
                "FTP_DL" to { ftpDownload(net, cfg) },
                "FTP_UL" to { ftpUpload(net, cfg) },
                "SFTP" to { sftp(net, cfg) }
            )
            for ((name, t) in tests) {
                if (cancelled) break
                val r = try { t() } catch (e: Throwable) { ServiceResult(name, false, e.message ?: e.javaClass.simpleName) }
                onResult(r)
            }
        } finally {
            mon.stop()
        }
    }

    // ---------- HTTP / HTTPS ----------

    private class Timing : EventListener() {
        var start = 0L; var dnsStart = 0L; var dnsEnd = 0L
        var connStart = 0L; var tlsStart = 0L; var tlsEnd = 0L; var connEnd = 0L
        var reqStart = 0L; var firstByte = 0L
        var protocol: Protocol? = null
        private fun now() = System.nanoTime()
        override fun callStart(call: Call) { start = now() }
        override fun dnsStart(call: Call, domainName: String) { if (dnsStart == 0L) dnsStart = now() }
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) { dnsEnd = now() }
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { if (connStart == 0L) connStart = now() }
        override fun secureConnectStart(call: Call) { tlsStart = now() }
        override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) { tlsEnd = now() }
        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
            connEnd = now(); this.protocol = protocol
        }
        override fun requestHeadersStart(call: Call) { if (reqStart == 0L) reqStart = now() }
        override fun responseHeadersStart(call: Call) { if (firstByte == 0L) firstByte = now() }
        fun ms(a: Long, b: Long) = if (a > 0 && b >= a) ((b - a) / 1_000_000).toInt() else null
    }

    private fun client(net: Network, timing: Timing) = OkHttpClient.Builder()
        .socketFactory(net.socketFactory)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = net.getAllByName(hostname).toList()
        })
        .eventListener(timing)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** Web page: DNS, TCP, TLS, time to first byte, full page time. Fresh connection every time. */
    private fun web(net: Network, name: String, url: String): ServiceResult {
        val tm = Timing()
        val c = client(net, tm)
        try {
            val host = try { java.net.URI(url).host } catch (e: Exception) { url }
            // Browser-like user agent: some sites (e.g. x.com) answer non-browsers differently.
            c.newCall(Request.Builder().url(url).header("Cache-Control", "no-cache")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android ${android.os.Build.VERSION.RELEASE}) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")
                .build()).execute().use { resp ->
                val bytes = resp.body?.bytes()?.size?.toLong() ?: 0L
                val end = System.nanoTime()
                val tcpEnd = if (tm.tlsStart > 0) tm.tlsStart else tm.connEnd
                return ServiceResult(
                    name, resp.isSuccessful, if (resp.isSuccessful) null else "HTTP ${resp.code}",
                    dnsMs = tm.ms(tm.dnsStart, tm.dnsEnd),
                    connectMs = tm.ms(tm.connStart, tcpEnd),
                    tlsMs = tm.ms(tm.tlsStart, tm.tlsEnd),
                    ttfbMs = tm.ms(tm.reqStart, tm.firstByte),
                    totalMs = tm.ms(tm.start, end),
                    bytes = bytes,
                    protocol = tm.protocol?.toString(),
                    detail = host + (resp.request.url.host.takeIf { it != host }?.let { " → $it" } ?: "")
                )
            }
        } finally {
            c.dispatcher.executorService.shutdown(); c.connectionPool.evictAll()
        }
    }

    /** Single-stream file download (like a classic HTTP DL drive-test KPI), max 10 s. */
    private fun httpDownload(net: Network, url: String): ServiceResult {
        val tm = Timing()
        val c = client(net, tm)
        try {
            c.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) return ServiceResult("HTTP_DL", false, "HTTP ${resp.code}")
                val (bytes, ms) = readFor(resp.body!!.byteStream())
                return ServiceResult(
                    "HTTP_DL", true,
                    dnsMs = tm.ms(tm.dnsStart, tm.dnsEnd),
                    ttfbMs = tm.ms(tm.reqStart, tm.firstByte),
                    totalMs = ms, bytes = bytes, mbps = mbps(bytes, ms),
                    protocol = tm.protocol?.toString()
                )
            }
        } finally {
            c.dispatcher.executorService.shutdown(); c.connectionPool.evictAll()
        }
    }

    // ---------- FTP ----------

    private fun ftpConnect(net: Network, cfg: ServiceConfig): Triple<FTPClient, Int, Int> {
        val ftp = FTPClient()
        ftp.setSocketFactory(net.socketFactory)        // control and data connections over mobile data
        ftp.connectTimeout = 10_000
        ftp.setDataTimeout(java.time.Duration.ofSeconds(15))
        val t0 = System.nanoTime()
        val addr = net.getByName(cfg.ftpHost)
        val dns = ((System.nanoTime() - t0) / 1_000_000).toInt()
        val t1 = System.nanoTime()
        ftp.connect(addr, 21)
        if (!ftp.login(cfg.ftpUser, cfg.ftpPass)) {
            runCatching { ftp.disconnect() }
            throw IllegalStateException("FTP login failed: ${ftp.replyString?.trim()}")
        }
        val login = ((System.nanoTime() - t1) / 1_000_000).toInt()
        ftp.enterLocalPassiveMode()
        ftp.setFileType(FTP.BINARY_FILE_TYPE)
        return Triple(ftp, dns, login)
    }

    private fun ftpDownload(net: Network, cfg: ServiceConfig): ServiceResult {
        val (ftp, dns, login) = ftpConnect(net, cfg)
        try {
            val t0 = System.nanoTime()
            val input = ftp.retrieveFileStream(cfg.ftpFile)
                ?: return ServiceResult("FTP_DL", false, ftp.replyString?.trim(), dnsMs = dns, connectMs = login)
            val (bytes, ms) = readFor(input) { if (it == 0L) firstData = System.nanoTime() }
            runCatching { input.close() }
            return ServiceResult(
                "FTP_DL", bytes > 0, if (bytes > 0) null else "no data",
                dnsMs = dns, connectMs = login,
                ttfbMs = if (firstData > 0) ((firstData - t0) / 1_000_000).toInt() else null,
                totalMs = ms, bytes = bytes, mbps = mbps(bytes, ms)
            )
        } finally {
            runCatching { ftp.abort() }
            runCatching { ftp.disconnect() }
        }
    }

    private fun ftpUpload(net: Network, cfg: ServiceConfig): ServiceResult {
        if (cfg.ftpUploadDir.isBlank()) return ServiceResult("FTP_UL", false, "no upload folder set")
        val (ftp, dns, login) = ftpConnect(net, cfg)
        try {
            val name = cfg.ftpUploadDir.trimEnd('/') + "/signalmap_${System.currentTimeMillis()}.bin"
            val out = ftp.storeFileStream(name)
                ?: return ServiceResult("FTP_UL", false, ftp.replyString?.trim(), dnsMs = dns, connectMs = login)
            val (bytes, ms) = writeFor(out)
            runCatching { out.close() }
            runCatching { ftp.completePendingCommand() }
            return ServiceResult("FTP_UL", bytes > 0, null, dnsMs = dns, connectMs = login,
                totalMs = ms, bytes = bytes, mbps = mbps(bytes, ms))
        } finally {
            runCatching { ftp.disconnect() }
        }
    }

    // ---------- SFTP ----------

    private fun sftp(net: Network, cfg: ServiceConfig): ServiceResult {
        val jsch = JSch()
        val t0 = System.nanoTime()
        val addr = net.getByName(cfg.sftpHost)
        val dns = ((System.nanoTime() - t0) / 1_000_000).toInt()
        val session = jsch.getSession(cfg.sftpUser, cfg.sftpHost, cfg.sftpPort)
        session.setPassword(cfg.sftpPass)
        // Test tool: the server's host key is not pinned.
        session.setConfig("StrictHostKeyChecking", "no")
        session.setSocketFactory(object : com.jcraft.jsch.SocketFactory {
            override fun createSocket(host: String, port: Int): Socket =
                net.socketFactory.createSocket(addr, port)
            override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
            override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
        })
        val t1 = System.nanoTime()
        session.connect(15_000)
        try {
            val ch = session.openChannel("sftp") as ChannelSftp
            ch.connect(10_000)
            val login = ((System.nanoTime() - t1) / 1_000_000).toInt()
            val t2 = System.nanoTime()
            val input = ch.get(cfg.sftpFile)
            val (bytes, ms) = readFor(input) { if (it == 0L) firstData = System.nanoTime() }
            runCatching { input.close() }
            ch.disconnect()
            return ServiceResult(
                "SFTP", bytes > 0, if (bytes > 0) null else "no data",
                dnsMs = dns, connectMs = login,
                ttfbMs = if (firstData > 0) ((firstData - t2) / 1_000_000).toInt() else null,
                totalMs = ms, bytes = bytes, mbps = if (bytes > 1_000_000) mbps(bytes, ms) else null
            )
        } finally {
            session.disconnect()
        }
    }

    // ---------- DNS ----------

    /**
     * Queries the operator's DNS servers (from the PDU session) directly over UDP on mobile data,
     * bypassing the phone's DNS cache: A and AAAA for each domain, plus one random name that
     * cannot be cached (full recursive lookup, answer NXDOMAIN).
     */
    private fun dnsTest(net: Network, cfg: ServiceConfig): ServiceResult {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val servers = cm?.getLinkProperties(net)?.dnsServers.orEmpty()
        if (servers.isEmpty()) return ServiceResult("DNS", false, "no DNS server in PDU session")
        val domains = cfg.dnsDomains.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
        val randomName = "sm-${Random.nextLong(1L shl 40).toString(36)}.example.org"

        val times = mutableListOf<Int>()
        var ok = 0; var fail = 0; var v6 = 0
        val lines = mutableListOf<String>()
        for (d in domains + randomName) {
            for (type in intArrayOf(1, 28)) {                    // A, AAAA
                if (d == randomName && type == 28) continue
                val r = dnsQuery(net, servers, d, type)
                val label = if (d == randomName) "random (uncached)" else d
                val t = if (type == 1) "A" else "AAAA"
                if (r == null) { fail++; lines += "$label $t: timeout"; continue }
                val (ms, rcode, answers) = r
                val good = rcode == 0 || (d == randomName && rcode == 3)
                if (good) { ok++; times += ms } else fail++
                if (type == 28 && answers > 0) v6++
                val rc = when (rcode) { 0 -> "$answers ans"; 2 -> "SERVFAIL"; 3 -> "NXDOMAIN"; 5 -> "REFUSED"; else -> "rcode $rcode" }
                lines += "$label $t: $ms ms, $rc"
            }
        }
        val sorted = times.sorted()
        val median = sorted.getOrNull(sorted.size / 2)
        return ServiceResult(
            "DNS", fail == 0, if (fail == 0) null else "$fail failed",
            dnsMs = median,
            totalMs = sorted.lastOrNull(),
            detail = "server ${servers.first().hostAddress} · ok $ok/${ok + fail} · AAAA ${v6}/${domains.size}\n" +
                    lines.joinToString("\n")
        )
    }

    /** One DNS query; returns (ms, rcode, answer count) or null on timeout (tries each server). */
    internal fun dnsQuery(net: Network, servers: List<InetAddress>, name: String, qtype: Int): Triple<Int, Int, Int>? {
        val id = Random.nextInt(0, 0xFFFF)
        val q = java.io.ByteArrayOutputStream().apply {
            write(id shr 8); write(id and 0xFF)
            write(0x01); write(0x00)                 // standard query, recursion desired
            write(0); write(1); write(0); write(0); write(0); write(0); write(0); write(0)
            name.trimEnd('.').split('.').forEach { label ->
                val b = label.toByteArray(Charsets.US_ASCII)
                write(b.size); write(b)
            }
            write(0)
            write(qtype shr 8); write(qtype and 0xFF)
            write(0); write(1)                       // class IN
        }.toByteArray()
        for (server in servers.take(2)) {
            val sock = java.net.DatagramSocket()
            try {
                net.bindSocket(sock)
                sock.soTimeout = 3_000
                val t0 = System.nanoTime()
                sock.send(java.net.DatagramPacket(q, q.size, InetSocketAddress(server, 53)))
                val buf = ByteArray(1500)
                while (true) {
                    val p = java.net.DatagramPacket(buf, buf.size)
                    sock.receive(p)
                    if (p.length < 12) continue
                    val rid = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                    if (rid != id) continue
                    val ms = ((System.nanoTime() - t0) / 1_000_000).toInt()
                    val rcode = buf[3].toInt() and 0x0F
                    val an = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
                    return Triple(ms, rcode, an)
                }
            } catch (e: java.net.SocketTimeoutException) {
                // try the next server
            } catch (e: Exception) {
                // network error: try the next server
            } finally {
                sock.close()
            }
        }
        return null
    }

    // ---------- helpers ----------

    @Volatile private var firstData = 0L

    /** Reads until EOF, 10 s or cancel. Returns (bytes, ms). */
    private fun readFor(input: InputStream, beforeFirst: (Long) -> Unit = {}): Pair<Long, Int> {
        firstData = 0L
        val buf = ByteArray(64 * 1024)
        var total = 0L
        val t0 = System.nanoTime()
        while (!cancelled && (System.nanoTime() - t0) / 1_000_000 < TRANSFER_MS) {
            if (total == 0L) beforeFirst(total)
            val n = input.read(buf)
            if (n < 0) break
            total += n
        }
        return total to ((System.nanoTime() - t0) / 1_000_000).toInt().coerceAtLeast(1)
    }

    private fun writeFor(out: OutputStream): Pair<Long, Int> {
        val chunk = Random.nextBytes(64 * 1024)
        var total = 0L
        val t0 = System.nanoTime()
        while (!cancelled && (System.nanoTime() - t0) / 1_000_000 < TRANSFER_MS && total < MAX_UPLOAD_BYTES) {
            out.write(chunk)
            total += chunk.size
        }
        out.flush()
        return total to ((System.nanoTime() - t0) / 1_000_000).toInt().coerceAtLeast(1)
    }

    private fun mbps(bytes: Long, ms: Int) = bytes * 8.0 / (ms * 1000.0)
}
