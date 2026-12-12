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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Config(
    val maxTcpMs: Int = 400,
    val maxRealMs: Int = 600,
    val minMbps: Double = 2.0,
    val target: Int = 50,
    val maxCandidates: Int = 0,     // 0 = 自动：至少 600，且随目标数放大（target×20）
    val workers: Int = 3,           // 同时运行的 Xray 进程数（并发太高会互相抢端口/抢 CPU）
    val startupTimeoutMs: Int = 8000, // Xray 冷启动等待上限
    val verbose: Boolean = false,   // 诊断模式：逐个节点输出完整错误原文
)

object Tester {

    // 用 DoH 解析节点域名，绕开本地 DNS 污染（Hiddify 也是类似思路）。
    // 写进 Xray 配置的 dns 段，出站 address 保持原域名，由 Xray 用 DoH 解析。
    private val DOH_SERVERS = arrayOf(
        "https://dns.alidns.com/dns-query",
        "https://doh.pub/dns-query",
    )

    /**
     * 取 Xray 的真实报错。用「排除法」而不是关键词白名单：
     * 正常启动只有版本横幅那两三行，其余输出基本都是错误/警告。
     * （上一版用白名单，导致 unknown field、fork failed 这类真实错误被过滤成空白。）
     */
    private fun pickError(raw: String): String =
        raw.lineSequence().map { it.trim() }
            .filter { l ->
                l.isNotEmpty() &&
                    !l.startsWith("Xray ") &&
                    !l.contains("Penetrates Everything") &&
                    !l.startsWith("A unified platform")
            }
            .distinct()
            .joinToString(" | ")
            .take(500)

    /** 把多行输出压成一行，便于在手机窄屏日志里完整显示。 */
    private fun String.oneLine(): String = replace('\r', '\n')
        .replace(Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F]"""), "")
        .replace('\n', ' ')
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

    /** 把「HTTP 层异常」与「Xray 核心日志」拼成一行可读的失败详情。 */
    private fun detailOf(httpMsg: String, coreMsg: String, fallback: String): String {
        val parts = ArrayList<String>()
        if (httpMsg.isNotBlank()) parts.add("HTTP: " + httpMsg.take(120))
        if (coreMsg.isNotBlank()) parts.add("核心: " + coreMsg.take(200))
        return if (parts.isEmpty()) fallback else parts.joinToString("；")
    }

    private fun isIp(s: String): Boolean =
        s.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) || s.contains(':')

    private fun isPrivateIp(s: String): Boolean =
        s.startsWith("127.") || s.startsWith("0.") || s.startsWith("10.") ||
            s.startsWith("192.168.") || s.startsWith("169.254.") ||
            (s.startsWith("172.") && s.substringAfter('.').substringBefore('.').toIntOrNull()?.let { it in 16..31 } == true)

    // DoH 解析缓存：节点域名通常重复出现，避免每条都发一次 HTTPS
    private val dnsCache = ConcurrentHashMap<String, String>()

    /**
     * 解析节点服务器域名。优先用 DoH 绕过本地 DNS 污染（Hiddify 默认就是这么做的），
     * 全部失败才回退系统 DNS。返回 null 表示实在解析不出来。
     */
    private fun resolve(host: String): String? {
        if (isIp(host)) return host
        dnsCache[host]?.let { return it }
        for (tpl in DOH_SERVERS) {
            try {
                val c = URL("$tpl?name=$host&type=A").openConnection() as HttpURLConnection
                c.connectTimeout = 3000; c.readTimeout = 3000
                c.setRequestProperty("Accept", "application/dns-json")
                val txt = c.inputStream.bufferedReader().use { it.readText() }
                c.disconnect()
                val answers = JSONObject(txt).optJSONArray("Answer") ?: continue
                for (i in 0 until answers.length()) {
                    val data = answers.getJSONObject(i).optString("data", "")
                    if (data.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) && !isPrivateIp(data)) {
                        dnsCache[host] = data
                        return data
                    }
                }
            } catch (_: Exception) {}
        }
        // 回退系统 DNS（仍可能被污染，但对于没被污染的域名够用）
        return try {
            val ip = InetAddress.getByName(host).hostAddress
            if (ip.isNullOrBlank() || isPrivateIp(ip)) null else { dnsCache[host] = ip; ip }
        } catch (_: Exception) { null }
    }

    // ───────── 阶段 1：解析 IP + TCP 连接延迟 ─────────
    // tcpMs 编码：>=0 延迟毫秒；-1 明确连不上（剔除）；-2 域名解析异常/污染（保留，交给 Xray DoH 救回）
    suspend fun tcpStage(nodes: List<Node>, cfg: Config, onProgress: (Int, Int) -> Unit): List<Node> =
        withContext(Dispatchers.IO) {
            val sem = Semaphore(200)
            val done = AtomicInteger(0)
            val res = coroutineScope {
                nodes.map { n ->
                    async {
                        sem.withPermit {
                            try {
                                val ip = resolve(n.host)
                                if (ip == null) {
                                    // 解析不出来不代表不可用：Xray 阶段会用域名再试
                                    n.tcpMs = -2
                                } else {
                                    // n.host 保留原域名做 SNI，n.ip 用解析出的真实 IP 建连
                                    n.ip = ip
                                    var best = Int.MAX_VALUE
                                    repeat(2) {
                                        val t = tcpPing(ip, n.port, 2000)
                                        if (t in 0 until best) best = t
                                    }
                                    n.tcpMs = if (best != Int.MAX_VALUE) best else -1
                                }
                            } catch (_: Exception) {
                                n.tcpMs = -2
                            }
                            onProgress(done.incrementAndGet(), nodes.size)
                            n
                        }
                    }
                }.awaitAll()
            }
            // 保留：TCP 达标的 + 解析异常待定的；剔除：明确连不上的
            res.filter { it.tcpMs == -2 || it.tcpMs in 0..cfg.maxTcpMs }
                .sortedBy { if (it.tcpMs < 0) Int.MAX_VALUE else it.tcpMs }
        }

    fun tcpPing(host: String, port: Int, timeout: Int): Int {
        val s = Socket()
        return try {
            val t0 = System.nanoTime()
            s.connect(InetSocketAddress(host, port), timeout)
            ((System.nanoTime() - t0) / 1_000_000).toInt()
        } catch (_: Exception) { -1 } finally { try { s.close() } catch (_: Exception) {} }
    }

    // ───────── 阶段 2：Xray 真实链路 延迟 + 下行速度 ─────────
    private val LATENCY_URLS = listOf(
        "https://cp.cloudflare.com/generate_204",
        "https://www.gstatic.com/generate_204",
        "http://cp.cloudflare.com/generate_204",
    )
    private val SPEED_URLS = listOf(
        "https://speed.cloudflare.com/__down?bytes=30000000",
        "https://cachefly.cachefly.net/10mb.test",
        "http://speed.cloudflare.com/__down?bytes=10000000",
    )

    /** 找到 Xray 可执行文件（打包为 libxray.so） */
    fun xrayFile(ctx: Context): File = File(ctx.applicationInfo.nativeLibraryDir, "libxray.so")

    /**
     * 端口分配：绝不用 ServerSocket(0) 取临时端口再交给 Xray 绑定。
     * 之前 6 个 worker 并发时，操作系统会立刻复用刚关闭的临时端口，
     * 两个 Xray 抢同一个端口 → 报 address already in use 退出 → 大量"Xray 启动失败"。
     * 改用单调递增的高位端口，一次测速内每个节点端口都不同。
     */
    private val portSeq = AtomicInteger(0)
    private fun freePort(): Int {
        for (i in 0 until 200) {
            val p = 31000 + (portSeq.getAndIncrement() % 20000)
            try { ServerSocket(p).use { return p } } catch (_: Exception) {}
        }
        return 31000 + (portSeq.getAndIncrement() % 20000)
    }

    /** 读掉 Xray 输出（警告/错误），避免管道写满阻塞，同时留下排障线索。 */
    private fun drain(proc: Process, sink: StringBuilder): Thread = Thread {
        try {
            val b = ByteArray(2048)
            while (true) {
                val n = proc.inputStream.read(b)
                if (n < 0) break
                // 必须按实际读取长度取字符串：之前整体转 String(b)，
                // 缓冲区没填满时尾部全是 NUL，日志里就出现一大串看不见的空白。
                synchronized(sink) {
                    if (sink.length < 16384) sink.append(String(b, 0, n, Charsets.UTF_8))
                }
            }
        } catch (_: Exception) {}
    }.apply { isDaemon = true }.also { it.start() }

    /**
     * 彻底回收子进程。只用 destroy() 不 waitFor() 会留下僵尸进程，
     * 累计几百个后 fork 会失败，表现就是大量"Xray 启动失败"。
     * 同时必须关掉三根管道，否则文件描述符泄漏（Too many open files）。
     */
    private fun stop(proc: Process) {
        try { proc.destroy() } catch (_: Exception) {}
        try {
            if (!proc.waitFor(1500, TimeUnit.MILLISECONDS)) {
                try { proc.destroyForcibly() } catch (_: Exception) {}
                try { proc.waitFor(1500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        try { proc.inputStream.close() } catch (_: Exception) {}
        try { proc.errorStream?.close() } catch (_: Exception) {}
        try { proc.outputStream.close() } catch (_: Exception) {}
    }

    /**
     * 通过本地代理端口向 host:destPort 发 HTTP CONNECT，返回已打通的 socket。
     * Xray 的 http 入站会先真正拨号到目标，成功后才回 200，
     * 所以这一步的结果能直接区分「节点打不通目标」和「代理层/HTTP 库的问题」。
     */
    private fun connectTunnel(localPort: Int, host: String, destPort: Int, timeoutMs: Int): Socket {
        val s = Socket()
        try {
            s.connect(InetSocketAddress("127.0.0.1", localPort), timeoutMs)
            s.soTimeout = timeoutMs
            val req = "CONNECT $host:$destPort HTTP/1.1\r\nHost: $host:$destPort\r\n\r\n"
            s.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
            s.getOutputStream().flush()
            val sb = StringBuilder()
            val ins = s.getInputStream()
            while (true) {
                val b = ins.read()
                if (b < 0) throw Exception("代理未回包就断开")
                sb.append(b.toChar())
                if (sb.length >= 4 && sb.endsWith("\r\n\r\n")) break
                if (sb.length > 2048) throw Exception("代理响应异常")
            }
            val first = sb.lineSequence().firstOrNull()?.trim().orEmpty()
            if (!first.contains(" 200")) throw Exception(first.ifBlank { "CONNECT 无状态行" })
            return s
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
    }

    /** 核心自检：用最简单的 http+freedom 配置启动一次 Xray，确认内核能被执行并监听端口。 */
    private fun selfCheck(ctx: Context, xray: File, timeoutMs: Int): Pair<Boolean, String> {
        val port = freePort()
        val cf = File(ctx.cacheDir, "selftest_$port.json")
        val out = StringBuilder()
        cf.writeText(JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("inbounds", JSONArray().put(JSONObject()
                .put("tag", "in").put("listen", "127.0.0.1").put("port", port)
                .put("protocol", "http")
                .put("settings", JSONObject())))
            .put("outbounds", JSONArray().put(JSONObject().put("tag", "direct").put("protocol", "freedom")))
            .toString())
        return try {
            val pb = ProcessBuilder(xray.absolutePath, "run", "-c", cf.absolutePath)
                .redirectErrorStream(true)
            pb.environment()["XRAY_LOCATION_ASSET"] = ctx.filesDir.absolutePath
            val p = pb.start()
            drain(p, out)
            val ok = waitPort(port, timeoutMs, p)
            stop(p)
            val msg = pickError(synchronized(out) { out.toString() }).ifBlank { "Xray 未监听端口" }
            ok to msg
        } catch (e: Exception) {
            false to (e.message ?: e.toString())
        } finally { cf.delete() }
    }

    /** 系统里是否有其它 VPN 在跑（Hiddify 等）——它会把 Xray 的出站流量一起接管，导致全部测速失败。 */
    private fun vpnActive(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        }
    } catch (_: Exception) { false }

    /**
     * 抽样：一半取 TCP 最快的，一半在整个候选池里均匀抽。
     * 只取最快会踩坑——大量 Cloudflare 优选 IP（104.x/172.64.x:80/443/2052）RTT 只有 20~40ms，
     * 但根本不是真代理，会把这批"假快"节点全排到前面，真节点反而测不到。
     */
    private fun spread(list: List<Node>, n: Int): List<Node> {
        if (list.size <= n) return list
        val fast = list.take(n / 2)
        val rest = list.drop(list.size / 2)
        if (rest.isEmpty()) return fast
        val rnd = java.util.Random(20261212L)
        val pick = LinkedHashSet<Node>()
        var guard = 0
        while (pick.size < n - fast.size && guard < n * 60) {
            pick.add(rest[rnd.nextInt(rest.size)]); guard++
        }
        return fast + pick
    }

    suspend fun realStage(
        ctx: Context, candidates: List<Node>, cfg: Config,
        onProgress: (tested: Int, total: Int, passed: Int) -> Unit,
        onPass: (Node) -> Unit,
        onDiag: (String) -> Unit = {},
        // 真实延迟测出来的节点（隧道真的把流量送到了目标），不管下行是否达标都回调一次。
        // 「真实测试订阅」就是拿这份数据：TCP 通没有意义，这里才算"真的通"。
        onLatencyOk: (Node) -> Unit = {},
    ): List<Node> = withContext(Dispatchers.IO) {
        val xray = xrayFile(ctx)
        require(xray.exists()) { "未找到内置代理核心 libxray.so，请使用 GitHub Actions 编译出的 APK" }
        xray.setExecutable(true)

        // 先自检，能立刻区分"内核根本跑不起来"与"节点配置被拒"
        if (vpnActive(ctx)) onDiag("⚠ 检测到其它 VPN/代理仍在运行，Xray 出站会被它接管，测速几乎必然全失败。请先关闭 Hiddify / v2rayNG 再测。")
        val (coreOk, coreMsg) = selfCheck(ctx, xray, cfg.startupTimeoutMs)
        if (!coreOk) onDiag("核心自检失败：${coreMsg.ifBlank { "Xray 未监听端口" }}")
        else onDiag("核心自检通过")

        // 同一 IP:端口 只留一条（同一台机器重复出现只会浪费测速名额）
        val uniq = ArrayList<Node>()
        val seen = HashSet<String>()
        for (n in candidates) if (seen.add("${n.ip}|${n.port}")) uniq.add(n)
        if (uniq.size != candidates.size) onDiag("去重后 ${uniq.size} 个（${candidates.size - uniq.size} 个重复 IP:端口 已合并）")

        // 测速范围：默认至少 600，目标越多放得越宽（按 TCP 延迟排序，测到目标数就停）
        val limit = if (cfg.maxCandidates > 0) cfg.maxCandidates
        else maxOf(600, cfg.target * 20).coerceAtMost(uniq.size)
        val list = spread(uniq, limit)
        onDiag("测速范围：从 ${uniq.size} 个初筛节点中抽样 ${list.size} 个（一半最快 + 一半均匀分布，凑满目标即停）")

        // 配置自检：三种 dns 写法各校验一次，挑出内核接受的那种，再用于全部节点
        list.firstOrNull()?.let {
            onDiag("配置自检：${configCheck(ctx, xray, it)}")
            if (dnsMode == "none") onDiag("⚠ 内核不接受自定义 DNS 段，测速目标域名将走系统 DNS；若大量「链路不通」根源在此")
        }
        val sem = Semaphore(cfg.workers)
        val tested = AtomicInteger(0)
        val passed = ArrayList<Node>()
        val reasons = HashMap<String, Int>()
        val lock = Any()
        val errReported = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        val dumps = AtomicInteger(0)

        fun reportError(s: String) {
            val m = pickError(s)
            if (m.isNotBlank() && errReported.size < 4 && errReported.add(m)) onDiag("核心报错：$m")
        }
        fun fail(why: String) {
            synchronized(lock) { reasons[why] = (reasons[why] ?: 0) + 1 }
        }

        coroutineScope {
            list.map { n ->
                async {
                    sem.withPermit {
                        ensureActive()
                        val full = synchronized(lock) { passed.size >= cfg.target }
                        if (!full) try {
                            val err = testOne(ctx, xray, n, cfg, { reportError(it) },
                                { if (cfg.verbose) onDiag(it) }, dumps, onLatencyOk)
                            if (err == null && n.realMs in 1..cfg.maxRealMs && n.mbps >= cfg.minMbps) {
                                synchronized(lock) { if (passed.size < cfg.target) { passed.add(n); onPass(n) } }
                            } else if (err != null) {
                                // 分组统计用简短原因，诊断模式额外打印每个节点的完整报错
                                fail(err.substringBefore(" :: "))
                                if (cfg.verbose) onDiag("✗ ${n.protocol} ${n.host}:${n.port} → $err")
                            } else fail("未达标(${n.realMs}ms/${"%.1f".format(n.mbps)}Mbps)")
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { fail("异常") }
                        onProgress(tested.incrementAndGet(), list.size, synchronized(lock) { passed.size })
                    }
                }
            }.awaitAll()
        }
        // 诊断汇总：让用户/开发者看到节点到底卡在哪一步
        synchronized(lock) {
            if (reasons.isNotEmpty()) {
                onDiag("失败原因：" + reasons.entries.sortedByDescending { it.value }
                    .joinToString("、") { "${it.key}×${it.value}" })
            }
        }
        synchronized(lock) { passed.sortedByDescending { it.mbps } }
    }

    /**
     * dns 段有三种写法，不同内核版本接受的 schema 不一样（新版改成 servers:[{address:...}] 的对象形式）。
     * 先自检挑出内核真正接受的那一种，再用于全部节点——
     * 否则"内核不认 dns 段"会让每一个节点都在载入配置时被拒（退出码 23），全灭。
     */
    private val DNS_MODES = listOf("new", "none", "legacy")
    @Volatile private var dnsMode: String = "none"

    /** 生成单个节点的测速配置：http 入站（域名交给 Xray 用 DoH 解析）+ DoH + 单出站。 */
    private fun buildTestConfig(outbound: JSONObject, port: Int, mode: String = dnsMode): JSONObject {
        val o = JSONObject().put("log", JSONObject().put("loglevel", "warning"))
        when (mode) {
            "new" -> o.put("dns", JSONObject()
                .put("servers", JSONArray()
                    .put(JSONObject().put("address", DOH_SERVERS[0]))
                    .put(JSONObject().put("address", DOH_SERVERS[1])))
                .put("queryStrategy", "UseIPv4"))
            "legacy" -> o.put("dns", JSONObject().put("servers", JSONArray(DOH_SERVERS)))
            else -> {}
        }
        return o
            .put("inbounds", JSONArray().put(JSONObject()
                .put("tag", "in").put("listen", "127.0.0.1").put("port", port)
                .put("protocol", "http")
                .put("settings", JSONObject())))
            .put("outbounds", JSONArray().put(outbound))
    }

    /**
     * 从内核输出里挑出最关键的一句。
     * 配置报错通常是 `Failed to start: main: failed to load config files: [x] > infra/conf: unknown field …`，
     * 前面全是包装，真正的字段错在最后一个 "> " 之后——只取这一句，日志再被截断也能看到要害。
     */
    private fun keyError(raw: String): String {
        val one = raw.oneLine().replace(Regex("""^Xray\s.*?anti-censorship\.\s*"""), "")
        if (one.isBlank()) return ""
        val key = if (one.contains("failed to load config files")) one.substringAfterLast("> ") else one
        return key.trim().take(280)
    }

    /** 写盘后跑一次内核 `-test`，返回 (退出码, 输出原文)。 */
    private fun testConfig(ctx: Context, xray: File, outbound: JSONObject, mode: String): Pair<String, String> {
        val cf = File(ctx.cacheDir, "nh_check.json")
        return try {
            cf.writeText(buildTestConfig(outbound, 31555, mode).toString())
            // -test 在不同内核版本下的位置不一致，两种写法都试，取第一种真正"校验"了的结果
            val variants = listOf(
                listOf("-test", "-c", cf.absolutePath),
                listOf("run", "-test", "-c", cf.absolutePath),
            )
            var code = "?"
            var txt = ""
            for (args in variants) {
                val p = ProcessBuilder(listOf(xray.absolutePath) + args)
                    .redirectErrorStream(true).start()
                val out = StringBuilder()
                val t = drain(p, out)
                try { p.waitFor(6000, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
                try { t.join(900) } catch (_: Exception) {}
                code = try { p.exitValue().toString() } catch (_: Exception) { "超时" }
                stop(p)
                txt = synchronized(out) { out.toString() }.oneLine()
                if (!(txt.contains("flag provided but not defined") || txt.contains("Incorrect Usage"))) break
            }
            code to txt
        } catch (e: Exception) {
            "?" to ("执行异常：" + (e.message ?: e.toString()))
        } finally { cf.delete() }
    }

    /**
     * 配置自检：先用三种 dns 写法各校验一次，挑出内核接受的那种；
     * 若三种都失败，再用纯 freedom 出站测一次——就能区分"骨架非法"和"这个节点配置非法"。
     */
    private fun configCheck(ctx: Context, xray: File, sample: Node): String {
        val outbound = sample.buildOutbound(allowInsecure = true) ?: return "样本节点无法生成出站配置"
        val lines = ArrayList<String>()
        var chosen = ""
        for (mode in DNS_MODES) {
            val (code, txt) = testConfig(ctx, xray, outbound, mode)
            val ok = code == "0"
            lines.add("dns=$mode ${if (ok) "通过" else "被拒($code) " + keyError(txt).ifBlank { "无输出" }}")
            if (ok) { chosen = mode; break }
        }
        if (chosen.isNotBlank()) {
            dnsMode = chosen
            return "已选定 dns=$dnsMode；" + lines.joinToString(" | ")
        }
        dnsMode = "none"
        val (fcode, ftxt) = testConfig(ctx, xray, JSONObject().put("tag", "direct").put("protocol", "freedom"), "none")
        val skeletonOk = fcode == "0"
        lines.add("纯freedom出站 " + (if (skeletonOk) "通过 → 骨架没问题，是这个节点的配置被拒"
        else "也被拒($fcode) " + keyError(ftxt).ifBlank { "无输出" }))
        return "三种 dns 写法都不被接受；" + lines.joinToString(" | ")
    }


    /** 返回 null 表示测试成功（结果写入 n）；否则返回失败原因。 */
    private fun testOne(
        ctx: Context, xray: File, n: Node, cfg: Config,
        reportError: (String) -> Unit,
        diag: (String) -> Unit = {},
        dumps: AtomicInteger = AtomicInteger(0),
        onLatencyOk: (Node) -> Unit = {},
    ): String? {
        val outbound = n.buildOutbound(allowInsecure = true) ?: return "不支持的协议/传输"
        val port = freePort()
        // 用 http inbound 而非 socks：Java 的 HttpURLConnection 走 SOCKS 时会先本地
        // 解析目标域名（国内被污染 → 代理去连错误 IP，全部"链路不通"）；
        // 走 HTTP 代理则把域名交给 CONNECT，由 Xray 自己的 DoH 解析，绕开污染。
        val conf = buildTestConfig(outbound, port)
        val cf = File(ctx.cacheDir, "xray_$port.json")
        cf.writeText(conf.toString())

        val out = StringBuilder()
        val pb = ProcessBuilder(xray.absolutePath, "run", "-c", cf.absolutePath)
            .redirectErrorStream(true)
        pb.environment()["XRAY_LOCATION_ASSET"] = ctx.filesDir.absolutePath
        val proc = try { pb.start() } catch (e: Exception) {
            cf.delete()
            val m = e.message ?: e.toString()
            reportError(m)
            return "Xray 执行失败(${m.take(60)})"
        }
        val drainer = drain(proc, out)
        try {
            if (!waitPort(port, cfg.startupTimeoutMs, proc)) {
                // 进程一退出 waitPort 就返回，但管道里的报错还没被读取线程读完。
                // 之前这里直接取快照，只抓到版本横幅，真正的配置报错全丢——
                // 先等进程回收、再等读取线程收尾，才能拿到完整原文。
                try { proc.waitFor(500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
                try { drainer.join(900) } catch (_: Exception) {}
                val raw = synchronized(out) { out.toString() }.trim()
                val code = try { proc.exitValue().toString() } catch (_: Exception) { "仍在运行" }
                reportError(raw)
                // 前 3 次启动失败：把 Xray 原文和实际写盘的配置全部打出来，避免再靠猜。
                if (dumps.getAndIncrement() < 3) {
                    // 「关键报错」放最前面：配置错在最后一个 "> " 之后，先给要害，日志被截断也能看
                    diag("  退出码=$code 关键报错=「${keyError(raw).ifEmpty { "无（Xray 未输出任何内容）" }}」")
                    diag("  配置=「${runCatching { cf.readText() }.getOrDefault("").oneLine().take(500)}」")
                }
                // 退出码 23 = Xray 载入/构建配置失败（例如 failed to load config files / unknown field），
                // 与"内核跑不起来"是两码事，单独归类才看得清比例。
                return if (code == "23") "配置被拒(退出码23)" else "Xray 启动失败"
            }
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))

            // 先用裸 socket 做一次 CONNECT 探测：Xray 会先真正拨号到目标再回 200，
            // 所以失败信息（502 / 直接断开 / 超时）比 HttpURLConnection 的模糊异常有用得多。
            // 探测失败不作为最终结论（避免内核行为差异导致误杀），只作为证据并入失败详情。
            val t0 = System.nanoTime()
            var probeErr = ""
            try {
                val tunnel = connectTunnel(port, "cp.cloudflare.com", 443, 4000)
                n.realMs = maxOf(((System.nanoTime() - t0) / 1_000_000).toInt(), 1)
                try { tunnel.close() } catch (_: Exception) {}
            } catch (e: Exception) {
                probeErr = (e.message ?: e.toString()).take(160)
            }

            // 真实延迟：经代理请求 generate_204，尝试所有 URL 取最小值（记录首个异常原文）
            val lerr = StringBuilder()
            var best = Int.MAX_VALUE
            for (u in LATENCY_URLS) {
                val t = httpLatency(u, proxy) { m -> if (lerr.isEmpty()) lerr.append(m) }
                if (t > 0) best = minOf(best, t)
            }
            if (best == Int.MAX_VALUE) {
                val xerr = pickError(synchronized(out) { out.toString() })
                val http = buildString {
                    if (probeErr.isNotBlank()) append("CONNECT $probeErr")
                    if (lerr.isNotBlank()) { if (isNotEmpty()) append(" / "); append(lerr) }
                }
                return "链路不通 :: " + detailOf(http, xerr, "无异常信息")
            }
            n.realMs = best
            // 到这里说明隧道真的把流量送到了目标（拿到了 204），先把这个事实记下来：
            // 即使后面下行不达标、或延迟超过阈值，它也是"真的能通"的节点。
            onLatencyOk(n)
            if (best > cfg.maxRealMs) return "延迟超标"

            // 下行速度（同时记录首个异常原文）
            val serr = StringBuilder()
            for (su in SPEED_URLS) {
                val mb = httpSpeed(su, proxy) { m -> if (serr.isEmpty()) serr.append(m) }
                if (mb > 0) { n.mbps = mb; break }
            }
            if (n.mbps <= 0) {
                val xerr = pickError(synchronized(out) { out.toString() })
                return "测速失败 :: " + detailOf(serr.toString(), xerr, "下载无数据")
            }
            return null
        } finally {
            stop(proc)
            cf.delete()
        }
    }

    private fun waitPort(port: Int, timeoutMs: Int, proc: Process): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            try { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 100); return true } }
            catch (_: Exception) { if (!proc.isAlive) return false }
            Thread.sleep(50)
        }
        return false
    }

    private fun httpLatency(url: String, proxy: Proxy, onErr: (String) -> Unit): Int = try {
        val c = URL(url).openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 4000
        c.useCaches = false
        c.setRequestProperty("Connection", "close")
        val t0 = System.nanoTime()
        val code = c.responseCode
        val ms = ((System.nanoTime() - t0) / 1_000_000).toInt()
        c.disconnect()
        if (code in 200..204) maxOf(ms, 1) else { onErr("HTTP $code"); -1 }
    } catch (e: Exception) {
        onErr((e.message ?: e.javaClass.simpleName).take(120)); -1
    }

    /** 下载最多 6 秒，从收到首字节开始计时，返回 Mbps */
    private fun httpSpeed(url: String, proxy: Proxy, onErr: (String) -> Unit): Double = try {
        val c = URL(url).openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 5000
        c.useCaches = false
        if (c.responseCode != 200) { c.disconnect(); onErr("HTTP ${c.responseCode}"); -1.0 } else {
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
            if (tStart == 0L) { onErr("无数据流"); -1.0 }
            else if (total < 50_000) { onErr("仅收到 ${total / 1024}KB"); -1.0 }
            else total * 8 / sec / 1_000_000
        }
    } catch (e: Exception) {
        onErr((e.message ?: e.javaClass.simpleName).take(120)); -1.0
    }
}
