package com.nodehunter.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.view.Gravity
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
import kotlinx.coroutines.launch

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

        val labels = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        labels.addView(label("TCP≤ms")); labels.addView(label("真实延迟≤ms"))
        labels.addView(label("下行≥Mbps")); labels.addView(label("节点数"))
        root.addView(labels)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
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
        listOf(etTcp, etReal, etMbps, etCount).forEach { row.addView(it) }
        root.addView(row)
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
        btns.addView(b("复制订阅") { copy(Base64.encodeToString(plainLinks.toByteArray(), Base64.NO_WRAP)) })
        btns.addView(b("初筛订阅") { exportPrescreen() })
        btns.addView(b("复制链接") { copy(plainLinks) })
        btns.addView(b("分享") { share() })
        root.addView(btns)

        // 日志操作：日志经常长过一屏，做成可复制 / 可全屏看 / 可清空
        val logBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        logBtns.addView(b("复制日志") { copy(fullLog(), "已复制完整日志，可直接粘贴发出") })
        logBtns.addView(b("全屏日志") { showLogDialog() })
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
            maxTcpMs = etTcp.text.toString().toIntOrNull() ?: 200,
            maxRealMs = etReal.text.toString().toIntOrNull() ?: 200,
            minMbps = etMbps.text.toString().toDoubleOrNull() ?: 5.0,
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

            // 初筛订阅包：把所有通过 TCP 初筛的节点整合成标准订阅内容。
            // 在 Xray 真实测速之前就生成，后续阶段失败/被停止也不影响导出。
            prescreenLinks = cand.joinToString("\n") { it.raw }
            prefs.edit().putString("prescreen", prescreenLinks).apply()
            log("初筛订阅包已就绪：${cand.size} 个节点（点「初筛订阅」导出，可导入 Hiddify / v2rayNG）")

            // 3 真实链路
            val res = Tester.realStage(this, cand, cfg,
                onProgress = { d, t, p ->
                    runOnUiThread { tvStatus.text = "③ 真实测速 $d/$t，已合格 $p/${cfg.target}"; progress.progress = d * 100 / t }
                },
                onPass = { n ->
                    found.add(n)
                    log("✔ ${n.protocol} ${n.host}:${n.port}  ${n.realMs}ms  ${"%.1f".format(n.mbps)}Mbps")
                },
                onDiag = { log(it) })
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
        val links = res.mapIndexed { i, n ->
            n.shareLink("NH-%02d-%dms-%.0fMbps".format(i + 1, n.realMs, n.mbps))
        }
        plainLinks = links.joinToString("\n")
        if (plainLinks.isNotEmpty()) prefs.edit().putString("last", plainLinks).apply()
        tvStatus.text = if (diag) {
            "诊断完成：前 20 个节点的完整报错见下方日志"
        } else (if (stopped) "已停止，" else "完成，") +
                "合格节点 ${res.size} 个（延迟≤${etReal.text}ms 且 下行≥${etMbps.text}Mbps）"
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

    /** 把 TCP 初筛通过的节点整合成订阅包并导出 */
    private fun exportPrescreen() {
        if (prescreenLinks.isEmpty()) {
            Toast.makeText(this, "还没有初筛结果，请先跑一次测试", Toast.LENGTH_SHORT).show(); return
        }
        val count = prescreenLinks.lines().size
        val b64 = Base64.encodeToString(prescreenLinks.toByteArray(), Base64.NO_WRAP)
        AlertDialog.Builder(this)
            .setTitle("初筛订阅包（$count 个节点）")
            .setItems(arrayOf("复制 Base64 订阅内容", "复制明文链接列表", "分享明文链接")) { _, which ->
                when (which) {
                    0 -> copy(b64, "已复制订阅内容（$count 个），可在 Hiddify / v2rayNG 里选「从剪贴板导入」")
                    1 -> copy(prescreenLinks, "已复制 $count 条明文链接")
                    2 -> shareText(prescreenLinks, "分享初筛订阅")
                }
            }.show()
    }

    /** 结果区 + 日志区的完整文本（复制 / 全屏查看共用） */
    private fun fullLog(): String = buildString {
        val res = tvResult.text.toString()
        if (res.isNotEmpty()) { append(res); append("\n\n") }
        append(tvLog.text)
    }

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

    private fun shareText(text: String, title: String) {
        if (text.isEmpty()) { Toast.makeText(this, "还没有结果", Toast.LENGTH_SHORT).show(); return }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
        }, title))
    }

    private fun share() = shareText(plainLinks, "分享节点")

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
