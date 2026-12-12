package com.nodehunter.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** 公开节点订阅源抓取 + 解析 + 去重 */
object Sources {
    val DEFAULT = listOf(
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/sub_merge.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/All_Configs_Sub.txt",
        "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/v2ray/super-sub.txt",
        "https://raw.githubusercontent.com/Leon406/SubCrawler/main/sub/share/v2",
        "https://raw.githubusercontent.com/peasoft/NoMoreWalls/master/list_raw.txt",
        "https://raw.githubusercontent.com/chengaopan/AutoMergePublicNodes/master/list_raw.txt",
        "https://raw.githubusercontent.com/ermaozi/get_subscribe/main/subscribe/v2ray.txt",
        "https://raw.githubusercontent.com/freefq/free/master/v2",
        "https://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub",
    )

    /** 国内直连 raw.githubusercontent.com 常不通，依次尝试镜像 */
    private fun candidates(url: String): List<String> {
        val m = Regex("""https://raw\.githubusercontent\.com/([^/]+)/([^/]+)/([^/]+)/(.+)""").matchEntire(url)
            ?: return listOf(url)
        val (u, r, b, p) = m.destructured
        return listOf(
            url,
            "https://cdn.jsdelivr.net/gh/$u/$r@$b/$p",
            "https://fastly.jsdelivr.net/gh/$u/$r@$b/$p",
            "https://gcore.jsdelivr.net/gh/$u/$r@$b/$p",
            "https://ghfast.top/$url",
        )
    }

    private fun httpGet(url: String, timeoutMs: Int = 20000): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) NodeHunter/1.0")
        if (c.responseCode == 200) c.inputStream.bufferedReader().use { it.readText() } else null
    } catch (_: Exception) { null }

    private fun decodeBody(body: String): List<String> {
        val t = body.trim()
        val text = if (t.contains("://")) t else try { Node.b64(t.replace("\n", "").replace("\r", "")) } catch (_: Exception) { "" }
        return text.lines().map { it.trim() }.filter { it.contains("://") }
    }

    /** 返回 (去重后的节点, 成功抓取的源数量) */
    suspend fun fetchAll(urls: List<String>, log: (String) -> Unit): Pair<List<Node>, Int> =
        withContext(Dispatchers.IO) {
            var ok = 0
            val lists = coroutineScope {
                urls.map { u ->
                    async {
                        var body: String? = null
                        for (c in candidates(u)) { body = httpGet(c); if (body != null) break }
                        if (body == null) { log("× 抓取失败 ${u.substringAfterLast('/')}"); emptyList() }
                        else {
                            val lines = decodeBody(body)
                            synchronized(this@Sources) { ok++ }
                            log("✓ ${u.substringAfter("com/").substringBefore("/master").substringBefore("/main")}  ${lines.size} 条")
                            lines
                        }
                    }
                }.awaitAll()
            }
            val seen = HashSet<String>()
            val nodes = ArrayList<Node>()
            for (line in lists.flatten()) {
                val n = Node.parse(line) ?: continue
                if (n.buildOutbound() == null) continue          // 提前剔除不支持的节点
                if (seen.add(n.key)) nodes.add(n)
            }
            nodes to ok
        }
}
