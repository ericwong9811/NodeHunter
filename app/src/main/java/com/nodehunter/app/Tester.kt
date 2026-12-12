package com.nodehunter.app

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class Config(
    val maxTcpMs: Int = 200,
    val maxRealMs: Int = 200,
    val minMbps: Double = 5.0,
    val target: Int = 50,
    val maxCandidates: Int = 600,   // TCP 通过后最多拿多少个进入真实测试
    val workers: Int = 6,           // 同时运行的 Xray 进程数
)

object Tester {

    // ───────── 阶段 1：解析 IP + TCP 连接延迟 ─────────
    suspend fun tcpStage(nodes: List<Node>, cfg: Config, onProgress: (Int, Int) -> Unit): List<Node> =
        withContext(Dispatchers.IO) {
            val sem = Semaphore(200)
            val done = AtomicInteger(0)
            val res = coroutineScope {
                nodes.map { n ->
                    async {
                        sem.withPermit {
                            try {
                                // 本地解析域名 → IP，Xray 直接用 IP 连接
                                val addr = InetAddress.getByName(n.host)
                                n.ip = addr.hostAddress ?: n.host
                                var best = Int.MAX_VALUE
                                repeat(2) {
                                    val t = tcpPing(addr, n.port, 1500)
                                    if (t in 0 until best) best = t
                                }
                                if (best != Int.MAX_VALUE) n.tcpMs = best
                            } catch (_: Exception) {}
                            onProgress(done.incrementAndGet(), nodes.size)
                            n
                        }
                    }
                }.awaitAll()
            }
            res.filter { it.tcpMs in 0..cfg.maxTcpMs }.sortedBy { it.tcpMs }
        }

    fun tcpPing(addr: InetAddress, port: Int, timeout: Int): Int {
        val s = Socket()
        return try {
            val t0 = System.nanoTime()
            s.connect(InetSocketAddress(addr, port), timeout)
            ((System.nanoTime() - t0) / 1_000_000).toInt()
        } catch (_: Exception) { -1 } finally { try { s.close() } catch (_: Exception) {} }
    }

    // ───────── 阶段 2：Xray 真实链路 延迟 + 下行速度 ─────────
    private val LATENCY_URLS = listOf(
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
    )
    private val SPEED_URLS = listOf(
        "https://speed.cloudflare.com/__down?bytes=30000000",
        "https://cachefly.cachefly.net/10mb.test",
    )

    /** 找到 Xray 可执行文件（打包为 libxray.so） */
    fun xrayFile(ctx: Context): File = File(ctx.applicationInfo.nativeLibraryDir, "libxray.so")

    suspend fun realStage(
        ctx: Context, candidates: List<Node>, cfg: Config,
        onProgress: (tested: Int, total: Int, passed: Int) -> Unit,
        onPass: (Node) -> Unit,
    ): List<Node> = withContext(Dispatchers.IO) {
        val xray = xrayFile(ctx)
        require(xray.exists()) { "未找到内置代理核心 libxray.so，请使用 GitHub Actions 编译出的 APK" }
        xray.setExecutable(true)

        val list = candidates.take(cfg.maxCandidates)
        val sem = Semaphore(cfg.workers)
        val tested = AtomicInteger(0)
        val passed = ArrayList<Node>()
        val lock = Any()

        coroutineScope {
            list.map { n ->
                async {
                    sem.withPermit {
                        ensureActive()
                        val full = synchronized(lock) { passed.size >= cfg.target }
                        if (!full) try {
                            testOne(ctx, xray, n, cfg)
                            if (n.realMs in 1..cfg.maxRealMs && n.mbps >= cfg.minMbps) {
                                synchronized(lock) { if (passed.size < cfg.target) { passed.add(n); onPass(n) } }
                            }
                        } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                        onProgress(tested.incrementAndGet(), list.size, synchronized(lock) { passed.size })
                    }
                }
            }.awaitAll()
        }
        synchronized(lock) { passed.sortedByDescending { it.mbps } }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun testOne(ctx: Context, xray: File, n: Node, cfg: Config) {
        val outbound = n.buildOutbound() ?: return
        val port = freePort()
        val conf = JSONObject()
            .put("log", JSONObject().put("loglevel", "none"))
            .put("inbounds", JSONArray().put(JSONObject()
                .put("tag", "in").put("listen", "127.0.0.1").put("port", port)
                .put("protocol", "socks")
                .put("settings", JSONObject().put("auth", "noauth").put("udp", false))))
            .put("outbounds", JSONArray().put(outbound))
        val cf = File(ctx.cacheDir, "xray_$port.json")
        cf.writeText(conf.toString())

        val pb = ProcessBuilder(xray.absolutePath, "run", "-c", cf.absolutePath)
            .redirectErrorStream(true)
        pb.environment()["XRAY_LOCATION_ASSET"] = ctx.filesDir.absolutePath
        val proc = pb.start()
        // 把输出读掉，避免管道写满阻塞
        Thread { try { val b = ByteArray(4096); while (proc.inputStream.read(b) >= 0) { } } catch (_: Exception) {} }
            .apply { isDaemon = true }.start()
        try {
            if (!waitPort(port, 3000, proc)) return
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))

            // 真实延迟：经代理请求 generate_204，最多 3 次取最小值（首次含冷启动握手）
            var best = Int.MAX_VALUE
            var fails = 0
            for (i in 0 until 3) {
                val t = httpLatency(LATENCY_URLS[i % LATENCY_URLS.size], proxy)
                if (t > 0) best = minOf(best, t) else if (++fails >= 2) return
            }
            if (best == Int.MAX_VALUE) return
            n.realMs = best
            if (best > cfg.maxRealMs) return        // 延迟不达标，省掉测速

            // 下行速度
            for (su in SPEED_URLS) {
                val mb = httpSpeed(su, proxy)
                if (mb > 0) { n.mbps = mb; break }
            }
        } finally {
            proc.destroy()
            try { if (!proc.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly() } catch (_: Exception) {}
            cf.delete()
        }
    }

    private fun waitPort(port: Int, timeoutMs: Int, proc: Process): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (!proc.isAlive) return false
            try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 100); return true } }
            catch (_: Exception) { Thread.sleep(50) }
        }
        return false
    }

    private fun httpLatency(url: String, proxy: Proxy): Int = try {
        val c = URL(url).openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 4000
        c.useCaches = false
        c.setRequestProperty("Connection", "close")
        val t0 = System.nanoTime()
        val code = c.responseCode
        val ms = ((System.nanoTime() - t0) / 1_000_000).toInt()
        c.disconnect()
        if (code in 200..204) maxOf(ms, 1) else -1
    } catch (_: Exception) { -1 }

    /** 下载最多 6 秒，从收到首字节开始计时，返回 Mbps */
    private fun httpSpeed(url: String, proxy: Proxy): Double = try {
        val c = URL(url).openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 5000
        c.useCaches = false
        if (c.responseCode != 200) { c.disconnect(); -1.0 } else {
            val buf = ByteArray(64 * 1024)
            var total = 0L
            var tStart = 0L
            c.inputStream.use { ins ->
                while (true) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    if (tStart == 0L) tStart = System.nanoTime()
                    total += r
                    if (System.nanoTime() - tStart > 6_000_000_000L) break
                }
            }
            c.disconnect()
            val sec = maxOf((System.nanoTime() - tStart) / 1e9, 0.1)
            if (tStart == 0L || total < 200_000) -1.0 else total * 8 / sec / 1_000_000
        }
    } catch (_: Exception) { -1.0 }
}
