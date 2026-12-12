package com.nodehunter.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    private lateinit var etTcp: EditText
    private lateinit var etReal: EditText
    private lateinit var etMbps: EditText
    private lateinit var etCount: EditText
    private lateinit var sourceList: LinearLayout
    private lateinit var btnStart: Button
    private lateinit var progress: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvResult: TextView
    private lateinit var scroll: ScrollView

    private var plainLinks = ""
    // TCP 初筛通过的原始分享链接（换行分隔），用于整合成订阅包
    private var prescreenLinks = ""
    // 节点清单用：本轮合格节点 / 本轮 TCP 可通节点 / 本轮真实可通节点
    private var lastPassed: List<Node> = emptyList()
    private var lastCand: List<Node> = emptyList()
    private var lastRealAll: List<Node> = emptyList()
    private val realOkList = java.util.Collections.synchronizedList(ArrayList<Node>())
    private var realThreshold = 600
    // IP → 国家代码缓存（ip-api 批量查询结果）
    private val geoCache = HashMap<String, String>()
    private val prefs by lazy { getSharedPreferences("nh", MODE_PRIVATE) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun space(h: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h))
    }

    private fun numField(hint: String, def: String): EditText = EditText(this).apply {
        this.hint = hint; setText(def)
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        textSize = 14f
    }

    private fun label(t: String) = TextView(this).apply {
        text = t; textSize = 12f; setTextColor(Color.DKGRAY)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    /** 步进按钮：点一下走一步；按住不放先等 0.4s，再每 90ms 连走一步（松手即停） */
    private fun smallBtn(t: String, f: () -> Unit) = Button(this).apply {
        text = t; textSize = 17f; isAllCaps = false; setPadding(0, 0, 0, 0)
        layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        val handler = Handler(Looper.getMainLooper())
        var tick: Runnable? = null
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    f()
                    val r = object : Runnable {
                        override fun run() { f(); handler.postDelayed(this, 90) }
                    }
                    tick = r
                    handler.postDelayed(r, 420)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    tick?.let { handler.removeCallbacks(it) }
                    tick = null
                    true
                }
                else -> false
            }
        }
    }

    /**
     * 一行阈值：标签 + [−] [输入框] [＋] 单位。
     * 手输与步进共用同一个输入框；步进按 step 的小数位格式化，避免 0.30000000000000004 这种脏值。
     */
    private fun stepperRow(
        title: String, field: EditText, unit: String,
        step: Double, min: Double, max: Double,
    ): LinearLayout {
        // 空值（用户清空过输入框）时按默认值回填，避免日志/配置里出现空白
        if (field.text.isBlank()) field.setText(field.hint)
        field.layoutParams = LinearLayout.LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT)
        field.textSize = 15f
        field.gravity = Gravity.CENTER
        field.inputType = if (step >= 1.0)
            InputType.TYPE_CLASS_NUMBER else
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL

        fun bump(dir: Int) {
            val def = field.hint.toString().toDoubleOrNull() ?: 0.0
            val cur = field.text.toString().toDoubleOrNull() ?: def
            val v = (cur + dir * step).coerceIn(min, max)
            val txt = if (step >= 1.0) v.toInt().toString() else String.format(Locale.US, "%.1f", v)
            field.setText(txt)
            field.setSelection(txt.length)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
            addView(TextView(this@MainActivity).apply {
                text = title; textSize = 13f; setTextColor(Color.DKGRAY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(smallBtn("−") { bump(-1) })
            addView(field)
            addView(smallBtn("＋") { bump(1) })
            addView(TextView(this@MainActivity).apply {
                text = unit; textSize = 12f; setTextColor(Color.GRAY)
                setPadding(dp(8), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
        }
    }

    private fun miniBtn(t: String, f: () -> Unit, w: Int = 54) = Button(this).apply {
        text = t; textSize = 12f; isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(dp(w), dp(34))
        setOnClickListener { f() }
    }

    /** 一条源 = 一个可编辑输入框 + 删除按钮 */
    private fun addSourceRow(url: String, prepend: Boolean = false) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(1), 0, dp(1))
        }
        val et = EditText(this).apply {
            setText(url)
            textSize = 12f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val del = miniBtn("×", { sourceList.removeView(row) }, 40)
        row.addView(et); row.addView(del)
        if (prepend) sourceList.addView(row, 0) else sourceList.addView(row)
    }

    private fun sourceTexts(): List<String> =
        (0 until sourceList.childCount).mapNotNull { i ->
            val row = sourceList.getChildAt(i) as? LinearLayout ?: return@mapNotNull null
            val et = row.getChildAt(0) as? EditText ?: return@mapNotNull null
            et.text.toString().trim().takeIf { it.startsWith("http") }
        }

    private fun loadSources(raw: String?) {
        sourceList.removeAllViews()
        val lines = raw?.lines()?.map { it.trim() }?.filter { it.startsWith("http") }
            ?.ifEmpty { Sources.DEFAULT.toList() } ?: Sources.DEFAULT.toList()
        lines.forEach { addSourceRow(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(10))
        }
        root.addView(TextView(this).apply { text = "节点猎手"; textSize = 23f; setTextColor(Color.BLACK) })
        root.addView(space(4))
        root.addView(TextView(this).apply {
            text = "抓取公开节点 → TCP 初筛 → 内置 Xray 真实链路测延迟/下行 → 输出合格节点订阅包。请先关闭手机上其它 VPN/代理，用国内网络直连测试。"
            textSize = 12f; setTextColor(Color.GRAY)
        })
        root.addView(space(10))

        // 一次性迁移：旧版默认阈值(200/200/5)对免费节点过严，放宽到 400/600/2。
        // 仅在仍是旧默认值时迁移，保留用户自定义过的阈值。
        if (!prefs.getBoolean("th_v2", false)) {
            val e = prefs.edit()
            if (prefs.getString("tcp", null) == "200") e.putString("tcp", "400")
            if (prefs.getString("real", null) == "200") e.putString("real", "600")
            if (prefs.getString("mbps", null) == "5") e.putString("mbps", "2")
            e.putBoolean("th_v2", true).apply()
        }
        etTcp = numField("400", prefs.getString("tcp", "400")!!)
        etReal = numField("600", prefs.getString("real", "600")!!)
        etMbps = numField("2", prefs.getString("mbps", "2")!!)
        etCount = numField("50", prefs.getString("count", "50")!!)
        // 每个阈值一行：可手输，也可按 −／＋ 步进。延迟类 10ms 一档，下行 0.1Mbps 一档。
        root.addView(stepperRow("TCP 初筛 ≤", etTcp, "ms", 10.0, 0.0, 5000.0))
        root.addView(stepperRow("真实延迟 ≤", etReal, "ms", 10.0, 0.0, 20000.0))
        root.addView(stepperRow("下行 ≥", etMbps, "Mbps", 0.1, 0.0, 1000.0))
        root.addView(stepperRow("目标节点数", etCount, "个", 1.0, 1.0, 500.0))
        root.addView(space(12))

        val srcHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        srcHeader.addView(TextView(this).apply {
            text = "订阅源（可编辑，点 × 删除）"; textSize = 13f; setTextColor(Color.DKGRAY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        srcHeader.addView(miniBtn("复制", { copy(sourceTexts().joinToString("\n"), "订阅源已复制", "订阅源为空") }, 48))
        srcHeader.addView(miniBtn("粘贴", { pasteSources() }, 48))
        root.addView(srcHeader)
        root.addView(space(4))

        sourceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val srcScroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#F2F2F2")) }
        srcScroll.addView(sourceList)
        root.addView(srcScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(148)))
        root.addView(space(4))

        val srcOps = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        srcOps.addView(miniBtn("＋ 添加一行", { addSourceRow("") }, 96))
        srcOps.addView(miniBtn("恢复默认", { loadSources(null) }, 80))
        srcOps.addView(miniBtn("清空", { sourceList.removeAllViews() }, 60))
        root.addView(srcOps)
        root.addView(space(10))

        btnStart = Button(this).apply {
            text = "开始抓取并测速"; setOnClickListener { toggle(false) }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
        }
        val btnDiag = Button(this).apply {
            text = "快速诊断"; textSize = 12f; setOnClickListener { toggle(true) }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val startRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        startRow.addView(btnStart); startRow.addView(btnDiag)
        root.addView(startRow)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        root.addView(progress)
        tvStatus = TextView(this).apply { textSize = 13f; setTextColor(Color.BLACK); text = "就绪" }
        root.addView(tvStatus)
        root.addView(space(6))

        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun b(t: String, f: () -> Unit) = Button(this).apply {
            text = t; textSize = 12f; setOnClickListener { f() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        // 按钮精简：原来「复制订阅 / 复制链接 / 分享」三个做的是同一件事（导出 plainLinks），
        // 合并成一个「导出合格」菜单；「初筛订阅」保留（导出 TCP 初筛那批）。
        btns.addView(b("节点清单") { showNodeList() })
        btns.addView(b("导出合格") { exportResult() })
        btns.addView(b("真实订阅") { exportReal() })
        root.addView(btns)

        // 日志操作同样合并：「复制 / 存txt / 全屏」收进「导出日志」菜单
        val logBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        logBtns.addView(b("导出日志") { exportLogMenu() })
        logBtns.addView(b("清空日志") { tvLog.text = ""; tvResult.text = "" })
        root.addView(logBtns)

        tvResult = TextView(this).apply {
            textSize = 11f; setTextColor(Color.parseColor("#1B5E20")); setTextIsSelectable(true)
            setPadding(0, 0, 0, dp(6))
        }
        tvLog = TextView(this).apply {
            textSize = 11f; setTextColor(Color.parseColor("#555555"))
            setTextIsSelectable(true)
            setOnLongClickListener { copy(fullLog(), "已复制完整日志"); true }
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#CFD8DC"))
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        inner.addView(tvResult); inner.addView(tvLog)
        scroll.addView(inner)
        val lpScroll = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        lpScroll.topMargin = dp(10)
        root.addView(scroll, lpScroll)
        setContentView(root)

        loadSources(prefs.getString("sources", null))
        prefs.getString("prescreen", null)?.let { prescreenLinks = it }
        prefs.getString("last", null)?.let {
            plainLinks = it
            tvResult.text = "上次结果：${it.lines().size} 条（点上方按钮复制/分享）"
        }
    }

    private fun toggle(diag: Boolean = false) {
        if (job?.isActive == true) { job?.cancel(); return }
        job = scope.launch { run(diag) }
    }

    private fun log(s: String) = runOnUiThread {
        tvLog.append(s + "\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun onVpn(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private suspend fun run(diag: Boolean = false) {
        if (!Tester.xrayFile(this).exists()) {
            Toast.makeText(this, "缺少代理核心 libxray.so，请使用 GitHub Actions 编译的 APK", Toast.LENGTH_LONG).show()
            return
        }
        if (onVpn()) {
            tvStatus.text = "检测到手机正在使用 VPN/代理：测速结果不代表国内直连，请先关闭后重试"
            return
        }
        val cfg = Config(
            maxTcpMs = etTcp.text.toString().toIntOrNull() ?: 400,
            maxRealMs = etReal.text.toString().toIntOrNull() ?: 600,
            minMbps = etMbps.text.toString().toDoubleOrNull() ?: 2.0,
            target = if (diag) 500 else (etCount.text.toString().toIntOrNull() ?: 50).coerceIn(1, 500),
            maxCandidates = if (diag) 20 else 0,   // 诊断模式只测 20 个，逐个打印报错原文
            verbose = diag,
        )
        val sources = sourceTexts()
        if (sources.isEmpty()) { tvStatus.text = "没有订阅源，请先粘贴或恢复默认"; return }
        prefs.edit().putString("tcp", etTcp.text.toString()).putString("real", etReal.text.toString())
            .putString("mbps", etMbps.text.toString()).putString("count", etCount.text.toString())
            .putString("sources", sources.joinToString("\n")).apply()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        btnStart.text = "停止"
        tvLog.text = ""; tvResult.text = ""; plainLinks = ""; prescreenLinks = ""
        if (diag) log("诊断模式：只测 TCP 最快的前 20 个节点，逐个输出 Xray 报错原文")
        val found = ArrayList<Node>()
        try {
            // 1 抓取
            tvStatus.text = "① 抓取订阅源…"; progress.isIndeterminate = true
            val (nodes, okSrc) = Sources.fetchAll(sources) { log(it) }
            progress.isIndeterminate = false
            if (nodes.isEmpty()) { tvStatus.text = "没有抓到节点（$okSrc 个源成功）。检查网络或换订阅源"; return }
            log("共解析出 ${nodes.size} 个可测节点")

            // 2 TCP
            val cand = Tester.tcpStage(nodes, cfg) { d, t ->
                runOnUiThread { tvStatus.text = "② TCP 初筛 $d/$t"; progress.progress = d * 100 / t }
            }
            log("TCP≤${cfg.maxTcpMs}ms：${cand.size} 个")
            if (cand.isEmpty()) { tvStatus.text = "没有节点通过 TCP 初筛，可放宽阈值"; return }
            lastCand = cand
            // TCP 通只说明端口开着，不代表能用（实测 112 个 TCP 通里 0 个能转发），
            // 所以不再提供"初筛订阅"，只把它当作省时间的前置过滤。
            prescreenLinks = cand.joinToString("\n") { it.raw }
            prefs.edit().putString("prescreen", prescreenLinks).apply()
            log("TCP 初筛 ${cand.size} 个（仅代表端口开着；能不能用要看下面的真实测试）")

            // 3 真实链路
            realOkList.clear()
            realThreshold = cfg.maxRealMs
            val res = Tester.realStage(this, cand, cfg,
                onProgress = { d, t, p ->
                    runOnUiThread { tvStatus.text = "③ 真实测速 $d/$t，已合格 $p/${cfg.target}"; progress.progress = d * 100 / t }
                },
                onPass = { n ->
                    found.add(n)
                    log("✔ ${n.protocol} ${n.host}:${n.port}  ${n.realMs}ms  ${"%.1f".format(n.mbps)}Mbps")
                },
                onDiag = { log(it) },
                onLatencyOk = { n -> realOkList.add(n) })
            finish(res, diag = diag)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 用户点停止：保留已测到的合格节点
            finish(found.sortedByDescending { it.mbps }, stopped = true, diag = diag)
            throw e
        } catch (e: Exception) {
            tvStatus.text = "出错：${e.message}"
        } finally {
            btnStart.text = "开始抓取并测速"
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun finish(res: List<Node>, stopped: Boolean = false, diag: Boolean = false) {
        // 快照本轮"真实可通"的节点（去重，按延迟升序）
        lastRealAll = synchronized(realOkList) {
            val seen = HashSet<String>()
            realOkList.filter { seen.add(it.key) }.sortedBy { it.realMs }
        }
        lastPassed = res
        val links = res.mapIndexed { i, n ->
            n.shareLink("NH-%02d-%dms-%.0fMbps".format(i + 1, n.realMs, n.mbps))
        }
        plainLinks = links.joinToString("\n")
        if (plainLinks.isNotEmpty()) prefs.edit().putString("last", plainLinks).apply()
        tvStatus.text = if (diag) {
            "诊断完成：前 20 个节点的完整报错见下方日志"
        } else (if (stopped) "已停止，" else "完成，") +
                "合格 ${res.size} 个 · 真实可通 ${lastRealAll.size} 个" +
                "（阈值：延迟≤${etReal.text}ms 下行≥${etMbps.text}Mbps）"
        tvResult.text = plainLinks
        progress.progress = 100
    }

    private fun copy(text: String, msg: String = "已复制", emptyMsg: String = "还没有结果") {
        if (text.isEmpty()) { Toast.makeText(this, emptyMsg, Toast.LENGTH_SHORT).show(); return }
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("nodes", text))
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun pasteSources() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val raw = cm.primaryClip?.let { if (it.itemCount > 0) it.getItemAt(0).coerceToText(this).toString() else "" }.orEmpty()
        val existing = sourceTexts().toSet()
        val add = raw.lines().map { it.trim() }
            .filter { it.startsWith("http") && it !in existing }.distinct()
        if (add.isEmpty()) { Toast.makeText(this, "剪贴板中没有新的订阅链接", Toast.LENGTH_SHORT).show(); return }
        // 倒序插到顶部，保持粘贴内容的原有顺序，且新源一眼可见
        add.asReversed().forEach { addSourceRow(it, prepend = true) }
        Toast.makeText(this, "已在顶部添加 ${add.size} 条", Toast.LENGTH_SHORT).show()
    }

    /**
     * 真实测试订阅：只收"隧道真的把流量送到目标"的节点。
     * 与原来的初筛订阅的区别——TCP 通只代表端口开着，实测下来 112 个 TCP 通里 0 个能用；
     * 真实延迟有值才说明这个节点真的在转发。
     */
    private fun exportReal() {
        val ok = lastRealAll.sortedBy { it.realMs }
        if (ok.isEmpty()) {
            Toast.makeText(
                this,
                "真实测试没有可用节点：TCP 能通的节点里，没有一个真的把流量转发出去",
                Toast.LENGTH_LONG
            ).show(); return
        }
        // 按当时使用的延迟阈值筛选；超阈值的只统计不导出，避免把 5 秒的节点塞进订阅
        val usable = ok.filter { it.realMs in 1..realThreshold }
        if (usable.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("真实可通 ${ok.size} 个，但都超过 ${realThreshold}ms")
                .setMessage("最快的一个是 ${ok.first().realMs}ms。\n\n把「真实延迟 ≤」调到 ${ok.first().realMs} 以上再跑一次，就能导出这些节点——它们确实能通，只是慢。")
                .setPositiveButton("知道了", null)
                .show(); return
        }
        val links = usable.mapIndexed { i, n ->
            n.shareLink("RT-%02d-%dms%s".format(
                i + 1, n.realMs, if (n.mbps > 0) "-%.0fMbps".format(n.mbps) else ""))
        }.joinToString("\n")
        val count = usable.size
        val b64 = Base64.encodeToString(links.toByteArray(), Base64.NO_WRAP)
        AlertDialog.Builder(this)
            .setTitle("真实测试订阅（$count 个，按延迟排序）")
            .setItems(arrayOf("复制 Base64 订阅内容", "复制明文链接列表", "分享明文链接")) { _, which ->
                when (which) {
                    0 -> copy(b64, "已复制订阅内容（$count 个），可在 Hiddify / v2rayNG 里选「从剪贴板导入」")
                    1 -> copy(links, "已复制 $count 条明文链接")
                    2 -> shareText(links, "分享真实测试订阅")
                }
            }.show()
    }

    /** 结果区 + 日志区的完整文本（复制 / 全屏查看共用） */
    private fun fullLog(): String = buildString {
        val res = tvResult.text.toString()
        if (res.isNotEmpty()) { append(res); append("\n\n") }
        append(tvLog.text)
    }

    /** 取输入框的有效值：空则回退到默认（与 Config 的默认值保持一致） */
    private fun eff(e: EditText, def: String): String =
        e.text.toString().ifBlank { e.hint?.toString()?.ifBlank { def } ?: def }

    /** 全屏查看日志：手机上一屏放不下长日志，这里给一个可滚动、可选择的视图 */
    private fun showLogDialog() {
        val text = fullLog()
        if (text.isEmpty()) { Toast.makeText(this, "还没有日志，先跑一次测试", Toast.LENGTH_SHORT).show(); return }
        val tv = TextView(this).apply {
            textSize = 11f; setTextColor(Color.parseColor("#333333"))
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        tv.text = text
        val sv = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("运行日志（${text.lines().size} 行）")
            .setView(sv)
            .setPositiveButton("复制全部") { _, _ -> copy(text, "已复制完整日志") }
            .setNegativeButton("关闭", null)
            .show()
    }

    /**
     * 把结果区 + 日志区导出成 txt：
     * Android 10+ 走 MediaStore 落到「下载/NodeHunter/」，文件管理器里直接能看到；
     * 更低版本写到 App 专属外部目录（无需存储权限）。
     */
    private fun exportLogTxt() {
        val text = fullLog()
        if (text.isBlank()) { Toast.makeText(this, "还没有日志，先跑一次测试", Toast.LENGTH_SHORT).show(); return }
        val now = Date()
        val name = "NodeHunter-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now) + ".txt"
        val head = buildString {
            append("节点猎手 · 运行日志\n")
            append("生成时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)).append("\n")
            append("阈值：TCP≤").append(eff(etTcp, "400")).append("ms  真实延迟≤").append(eff(etReal, "600"))
                .append("ms  下行≥").append(eff(etMbps, "2.0")).append("Mbps  目标 ")
                .append(eff(etCount, "50")).append(" 个\n")
            append("机型：").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
                .append(" / Android ").append(Build.VERSION.RELEASE).append("\n")
            append("----------------------------------------------\n")
        }
        val body = head + text + "\n"
        try {
            var uri: Uri? = null
            val shown: String
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/NodeHunter")
                }
                uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("系统未返回文件位置")
                contentResolver.openOutputStream(uri)?.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    ?: throw IllegalStateException("无法写入文件")
                shown = "下载/NodeHunter/$name"
            } else {
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, "NodeHunter")
                dir.mkdirs()
                val f = File(dir, name)
                f.writeText(body)
                shown = f.absolutePath
            }
            val builder = AlertDialog.Builder(this)
                .setTitle("日志已存为 txt")
                .setMessage("位置：\n$shown\n\n大小：${body.toByteArray().size / 1024} KB")
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制路径") { _, _ -> copy(shown, "路径已复制") }
            if (uri != null) {
                val u = uri
                builder.setNegativeButton("分享文件") { _, _ ->
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, u)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "分享日志文件"))
                }
            }
            builder.show()
        } catch (e: Exception) {
            Toast.makeText(this, "保存失败：" + (e.message ?: e.toString()), Toast.LENGTH_LONG).show()
        }
    }

    /** 导出合格节点（合并了原「复制订阅 / 复制链接 / 分享」三个按钮） */
    private fun exportResult() {
        if (plainLinks.isEmpty()) {
            Toast.makeText(this, "还没有合格节点，先跑一次测速", Toast.LENGTH_SHORT).show(); return
        }
        val n = plainLinks.lines().count { it.isNotBlank() }
        AlertDialog.Builder(this)
            .setTitle("导出合格节点（$n 个）")
            .setItems(arrayOf("复制 Base64 订阅（导入 Hiddify / v2rayNG）", "复制明文链接", "分享明文链接")) { _, which ->
                when (which) {
                    0 -> copy(Base64.encodeToString(plainLinks.toByteArray(), Base64.NO_WRAP), "已复制订阅内容（$n 个）")
                    1 -> copy(plainLinks, "已复制 $n 条明文链接")
                    2 -> shareText(plainLinks, "分享节点")
                }
            }.show()
    }

    /** 导出日志（合并了原「复制日志 / 存为txt / 全屏日志」三个按钮） */
    private fun exportLogMenu() {
        if (fullLog().isBlank()) {
            Toast.makeText(this, "还没有日志，先跑一次测试", Toast.LENGTH_SHORT).show(); return
        }
        AlertDialog.Builder(this)
            .setTitle("导出日志")
            .setItems(arrayOf("复制全文到剪贴板", "存为 txt 文件", "全屏查看")) { _, which ->
                when (which) {
                    0 -> copy(fullLog(), "已复制完整日志，可直接粘贴发出")
                    1 -> exportLogTxt()
                    2 -> showLogDialog()
                }
            }.show()
    }

    /** 把 IP 批量换成国家代码：ip-api 免费批量接口，一次最多 100 个 */
    /**
     * 归属地查询。先用 ip-api 批量接口（明文 HTTP，已在 Manifest 打开 usesCleartextTraffic），
     * 全部失败时退到 HTTPS 逐个查（ipwho.is），避免"一次接口不通就全是白旗"。
     */
    private suspend fun lookupGeo(ips: List<String>) = withContext(Dispatchers.IO) {
        val todo = ips.map { it.trim() }.filter { it.isNotEmpty() && !geoCache.containsKey(it) }.distinct()
        if (todo.isEmpty()) return@withContext
        var batchWorked = false
        todo.chunked(100).forEach { chunk ->
            try {
                val body = JSONArray(chunk).toString()
                val c = URL("http://ip-api.com/batch?fields=query,countryCode").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.doOutput = true
                c.connectTimeout = 6000
                c.readTimeout = 6000
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
                val txt = c.inputStream.bufferedReader().use { it.readText() }
                c.disconnect()
                val arr = JSONArray(txt)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val q = o.optString("query")
                    val cc = o.optString("countryCode")
                    if (q.isNotBlank() && cc.length == 2) geoCache[q] = cc
                }
                batchWorked = true
            } catch (_: Exception) {}
        }
        if (batchWorked) return@withContext
        // 兜底：HTTPS 逐个查，限并发 6、最多 80 个，避免被限流
        val missing = todo.filter { !geoCache.containsKey(it) }.take(80)
        if (missing.isEmpty()) return@withContext
        val sem = Semaphore(6)
        coroutineScope {
            missing.map { ip -> async { sem.withPermit { lookupOne(ip) } } }.awaitAll()
        }
    }

    private fun lookupOne(ip: String) {
        try {
            val c = URL("https://ipwho.is/$ip").openConnection() as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 5000
            val txt = c.inputStream.bufferedReader().use { it.readText() }
            c.disconnect()
            val o = JSONObject(txt)
            val cc = o.optString("country_code")
            if (o.optBoolean("success", false) && cc.length == 2) geoCache[ip] = cc
        } catch (_: Exception) {}
    }

    /** 国家代码 → 国旗 emoji；查不到就显示白旗，不编造 */
    private fun flag(ip: String): String {
        val cc = geoCache[ip]?.uppercase().orEmpty()
        if (cc.length != 2 || !cc.all { it in 'A'..'Z' }) return "🏳"
        val a = 0x1F1E6 + (cc[0] - 'A')
        val b = 0x1F1E6 + (cc[1] - 'A')
        return String(Character.toChars(a)) + String(Character.toChars(b))
    }

    /** 节点清单：地址、端口、协议、真实延迟/下行，带国旗 */
    private fun showNodeList() {
        val passed = lastPassed
        val realAll = lastRealAll
        val raw: List<Node>
        val mode: String
        when {
            passed.isNotEmpty() -> { raw = passed; mode = "合格" }
            realAll.isNotEmpty() -> { raw = realAll; mode = "真实可通" }
            else -> {
                Toast.makeText(
                    this,
                    "这一轮没有任何节点真的连通（TCP 通 ≠ 能用），先跑一次测速再看看",
                    Toast.LENGTH_LONG
                ).show(); return
            }
        }
        // 同一 host:port 只留一条（订阅里重复收录的太多了）
        val seen = LinkedHashSet<String>()
        val list = raw.filter { seen.add("${it.host}:${it.port}") }
        val dup = raw.size - list.size
        val tv = TextView(this).apply {
            textSize = 12f; setTextColor(Color.parseColor("#222222")); setTextIsSelectable(true)
            setPadding(dp(14), dp(10), dp(14), dp(10)); text = "正在解析归属地…"
        }
        val sv = ScrollView(this).apply { addView(tv) }
        val title = if (mode == "合格")
            "合格 ${list.size} 个" + (if (dup > 0) "（已合并 $dup 个重复）" else "")
        else
            "真实可通 ${list.size} 个（阈值 ≤${realThreshold}ms）" +
                    (if (dup > 0) "，已合并 $dup 个重复" else "")
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(sv)
            .setPositiveButton("复制清单") { _, _ -> }
            .setNegativeButton("关闭", null)
            .create()
        dlg.setOnShowListener {
            // 按钮点了不关窗，方便复制完继续看
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                copy(tv.text.toString(), "已复制节点清单")
            }
        }
        dlg.show()
        scope.launch {
            lookupGeo(list.map { if (it.ip.isBlank()) it.host else it.ip })
            val sb = StringBuilder()
            list.forEachIndexed { i, n ->
                val ip = if (n.ip.isBlank()) n.host else n.ip
                val cc = geoCache[ip]?.uppercase().orEmpty()
                sb.append("%2d. %s %s  %s:%d  %s".format(
                    i + 1, flag(ip), if (cc.isBlank()) "??" else cc, n.host, n.port, n.protocol))
                // 这里的 realMs 一定是隧道真的跑通后的延迟，不是 CONNECT 探测值
                sb.append("  ${n.realMs}ms")
                if (n.mbps > 0) sb.append("  ${"%.1f".format(n.mbps)}Mbps") else sb.append("  未测速")
                if (mode != "合格" && n.realMs > realThreshold) sb.append("  ⚠超阈值")
                sb.append("\n")
            }
            sb.append(
                if (mode == "合格") "\n（合格 = 真实延迟与下行都达标）"
                else "\n（这些节点真的能转发流量；标「⚠超阈值」的只是慢，调高「真实延迟 ≤」再跑即可导出）"
            )
            if (list.count { geoCache[if (it.ip.isBlank()) it.host else it.ip] == null } > list.size / 2) {
                sb.append("\n（多数节点归属地查不到：域名节点解析失败，或查询接口被限流）")
            }
            tv.text = sb.toString()
        }
    }

    private fun shareText(text: String, title: String) {
        if (text.isEmpty()) { Toast.makeText(this, "还没有结果", Toast.LENGTH_SHORT).show(); return }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
        }, title))
    }

    private fun share() = shareText(plainLinks, "分享节点")

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
