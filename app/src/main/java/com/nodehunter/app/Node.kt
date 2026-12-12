package com.nodehunter.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/** 一个代理节点：保留原始分享链接，并能生成 Xray outbound 配置。 */
class Node(
    val protocol: String,            // vmess / vless / trojan / ss
    val host: String,
    val port: Int,
    val secret: String,              // uuid 或密码
    val params: Map<String, String>, // 统一后的参数
    val raw: String,
    val vmessJson: JSONObject? = null,
) {
    var ip: String = host            // 本地解析后的 IP（避免 Xray 在安卓上无法解析域名）
    var tcpMs: Int = -1
    var realMs: Int = -1
    var mbps: Double = 0.0

    val key get() = "$protocol|$host|$port|$secret"

    private fun isIp(s: String) = s.contains(':') || s.matches(Regex("""\d+\.\d+\.\d+\.\d+"""))

    /** 生成带测速结果备注的分享链接 */
    fun shareLink(name: String): String = when (protocol) {
        "vmess" -> {
            val j = JSONObject(vmessJson!!.toString())
            j.put("ps", name)
            "vmess://" + Base64.encodeToString(j.toString().toByteArray(), Base64.NO_WRAP)
        }
        else -> raw.substringBefore('#') + "#" +
                URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    }

    /** 不支持的传输方式返回 null */
    fun buildOutbound(allowInsecure: Boolean = true): JSONObject? {
        val o = JSONObject().put("tag", "proxy")
        val settings = JSONObject()
        when (protocol) {
            "vmess" -> {
                o.put("protocol", "vmess")
                val user = JSONObject().put("id", secret)
                    .put("alterId", params["aid"]?.toIntOrNull() ?: 0)
                    .put("security", params["scy"]?.ifBlank { "auto" } ?: "auto")
                settings.put("vnext", JSONArray().put(JSONObject()
                    .put("address", ip).put("port", port)
                    .put("users", JSONArray().put(user))))
            }
            "vless" -> {
                o.put("protocol", "vless")
                val user = JSONObject().put("id", secret).put("encryption", params["encryption"]?.ifBlank { "none" } ?: "none")
                params["flow"]?.takeIf { it.isNotBlank() }?.let { user.put("flow", it) }
                settings.put("vnext", JSONArray().put(JSONObject()
                    .put("address", ip).put("port", port)
                    .put("users", JSONArray().put(user))))
            }
            "trojan" -> {
                o.put("protocol", "trojan")
                settings.put("servers", JSONArray().put(JSONObject()
                    .put("address", ip).put("port", port).put("password", secret)))
            }
            "ss" -> {
                o.put("protocol", "shadowsocks")
                settings.put("servers", JSONArray().put(JSONObject()
                    .put("address", ip).put("port", port)
                    .put("method", params["method"] ?: return null).put("password", secret)))
            }
            else -> return null
        }
        o.put("settings", settings)
        o.put("streamSettings", buildStream(allowInsecure) ?: return null)
        return o
    }

    @Suppress("UNUSED_PARAMETER")
    private fun buildStream(allowInsecure: Boolean): JSONObject? {
        val net = (params["net"]?.ifBlank { null } ?: "tcp").lowercase()
        val hostHdr = params["host"].orEmpty()
        val path = params["path"].orEmpty()
        val st = JSONObject()
        val security = (params["security"]?.ifBlank { null } ?: "none").lowercase()

        when (net) {
            "tcp", "raw" -> {
                st.put("network", "tcp")
                if (params["headerType"] == "http") {
                    st.put("tcpSettings", JSONObject().put("header", JSONObject()
                        .put("type", "http")
                        .put("request", JSONObject()
                            .put("path", JSONArray().put(path.ifBlank { "/" }))
                            .put("headers", JSONObject().put("Host", JSONArray().put(hostHdr.ifBlank { host }))))))
                }
            }
            "ws" -> {
                st.put("network", "ws")
                st.put("wsSettings", JSONObject().put("path", path.ifBlank { "/" })
                    .put("headers", JSONObject().put("Host", hostHdr.ifBlank { host })))
            }
            "grpc" -> {
                st.put("network", "grpc")
                st.put("grpcSettings", JSONObject()
                    .put("serviceName", params["serviceName"] ?: path)
                    .put("multiMode", params["mode"] == "multi"))
            }
            "h2", "http" -> {
                st.put("network", "http")
                st.put("httpSettings", JSONObject().put("path", path.ifBlank { "/" })
                    .put("host", JSONArray().put(hostHdr.ifBlank { host })))
            }
            "httpupgrade" -> {
                st.put("network", "httpupgrade")
                st.put("httpupgradeSettings", JSONObject().put("path", path.ifBlank { "/" })
                    .put("host", hostHdr.ifBlank { host }))
            }
            "xhttp", "splithttp" -> {
                st.put("network", "xhttp")
                val x = JSONObject().put("path", path.ifBlank { "/" }).put("host", hostHdr.ifBlank { host })
                params["mode"]?.takeIf { it.isNotBlank() }?.let { x.put("mode", it) }
                st.put("xhttpSettings", x)
            }
            else -> return null // kcp/quic 等暂不支持
        }

        val sni = params["sni"]?.ifBlank { null }
            ?: hostHdr.ifBlank { null }
            ?: host.takeIf { !isIp(it) }

        when (security) {
            "tls" -> {
                st.put("security", "tls")
                val t = JSONObject()
                sni?.let { t.put("serverName", it) }
                params["fp"]?.takeIf { it.isNotBlank() }?.let { t.put("fingerprint", it) }
                params["alpn"]?.takeIf { it.isNotBlank() }?.let {
                    t.put("alpn", JSONArray(it.split(",")))
                }
                // 注意：Xray 26 已彻底移除 allowInsecure，写进配置会被内核在载入阶段直接拒绝：
                //   common/errors: The feature "allowInsecure" has been removed and migrated to
                //   "pinnedPeerCertSha256"(pcs) and "verifyPeerCertByName"(vcn)
                // 所以这里不能再输出该字段（保留 allowInsecure 参数只为不改调用方语义）。
                // 代价是自签/域名与证书不符的节点会握手失败——这类节点本身也不可用。
                st.put("tlsSettings", t)
            }
            "reality" -> {
                // reality 必须有真实 serverName 与 publicKey；写成空串会被 Xray 在加载配置时直接拒绝，
                // 表现为"启动失败"且信息含糊。这类节点本身就不可用，明确归到"不支持"更利于统计。
                val sn = sni?.takeIf { it.isNotBlank() } ?: return null
                val pbk = params["pbk"]?.takeIf { it.isNotBlank() } ?: return null
                st.put("security", "reality")
                val r = JSONObject()
                    .put("serverName", sn)
                    .put("fingerprint", params["fp"]?.takeIf { it.isNotBlank() } ?: "chrome")
                    .put("publicKey", pbk)
                params["sid"]?.takeIf { it.isNotBlank() }?.let { r.put("shortId", it) }
                params["spx"]?.takeIf { it.isNotBlank() }?.let { r.put("spiderX", it) }
                st.put("realitySettings", r)
            }
            "none", "" -> {}
            else -> return null
        }
        return st
    }

    companion object {
        private val SS_METHODS = setOf(
            "aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "chacha20-poly1305",
            "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305"
        )

        fun b64(s: String): String {
            var t = s.trim().replace('-', '+').replace('_', '/')
            while (t.length % 4 != 0) t += "="
            return String(Base64.decode(t, Base64.DEFAULT), Charsets.UTF_8)
        }

        // URLDecoder 会把 '+' 解成空格，破坏 base64(pbk/sid) 及含 '+' 的 path/密码。
        // 先把字面 '+' 转义为 %2B，解码后仍是 '+'，而 %20 照常解为空格。
        private fun dec(s: String) = try { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { s }

        private fun query(q: String?): Map<String, String> {
            if (q.isNullOrBlank()) return emptyMap()
            val m = HashMap<String, String>()
            for (kv in q.split('&')) {
                if (kv.isEmpty()) continue
                val i = kv.indexOf('=')
                if (i < 0) m[kv] = "" else m[kv.substring(0, i)] = dec(kv.substring(i + 1))
            }
            return m
        }

        /** 拆 host:port，支持 [ipv6]:port */
        private fun hostPort(s: String): Pair<String, Int>? {
            val t = s.trimEnd('/')
            val i = t.lastIndexOf(':')
            if (i <= 0) return null
            val h = t.substring(0, i).trim('[', ']')
            val p = t.substring(i + 1).toIntOrNull() ?: return null
            if (h.isBlank() || p !in 1..65535) return null
            return h to p
        }

        fun parse(line: String): Node? = try {
            val l = line.trim()
            when {
                l.startsWith("vmess://") -> parseVmess(l)
                l.startsWith("vless://") -> parseUrl(l, "vless")
                l.startsWith("trojan://") -> parseUrl(l, "trojan")
                l.startsWith("ss://") -> parseSs(l)
                else -> null
            }
        } catch (_: Exception) { null }

        private fun parseVmess(l: String): Node? {
            val j = JSONObject(b64(l.removePrefix("vmess://")))
            val host = j.optString("add").trim()
            val port = j.optString("port").toIntOrNull() ?: return null
            val id = j.optString("id")
            if (host.isBlank() || id.isBlank()) return null
            val p = mapOf(
                "aid" to j.optString("aid", "0"), "net" to j.optString("net", "tcp"),
                "headerType" to j.optString("type"), "host" to j.optString("host"),
                "path" to j.optString("path"),
                "security" to (if (j.optString("tls") == "tls") "tls" else "none"),
                "sni" to j.optString("sni"), "alpn" to j.optString("alpn"),
                "fp" to j.optString("fp"), "scy" to j.optString("scy", "auto"),
                "serviceName" to j.optString("path"),
            )
            return Node("vmess", host, port, id, p, l, j)
        }

        private fun parseUrl(l: String, scheme: String): Node? {
            var rest = l.removePrefix("$scheme://")
            rest = rest.substringBefore('#')
            val q = query(rest.substringAfter('?', ""))
            rest = rest.substringBefore('?')
            val at = rest.lastIndexOf('@')
            if (at < 0) return null
            val secret = dec(rest.substring(0, at))
            val (h, p) = hostPort(rest.substring(at + 1)) ?: return null
            val params = HashMap<String, String>()
            params.putAll(q)
            params["net"] = q["type"] ?: "tcp"
            params["headerType"] = q["headerType"] ?: ""
            if (scheme == "trojan" && !q.containsKey("security")) params["security"] = "tls"
            return Node(scheme, h, p, secret, params, l)
        }

        private fun parseSs(l: String): Node? {
            var rest = l.removePrefix("ss://").substringBefore('#')
            val q = rest.substringAfter('?', "")
            if (q.contains("plugin")) return null // 带插件的 SS 暂不支持
            rest = rest.substringBefore('?')
            val method: String; val pass: String; val h: String; val p: Int
            if (rest.contains('@')) {
                val at = rest.lastIndexOf('@')
                var ui = rest.substring(0, at)
                if (!ui.contains(':')) ui = b64(ui) else ui = dec(ui)
                method = ui.substringBefore(':'); pass = ui.substringAfter(':')
                val hp = hostPort(rest.substring(at + 1)) ?: return null
                h = hp.first; p = hp.second
            } else {
                val d = b64(rest)
                val at = d.lastIndexOf('@')
                if (at < 0) return null
                method = d.substring(0, at).substringBefore(':')
                pass = d.substring(0, at).substringAfter(':')
                val hp = hostPort(d.substring(at + 1)) ?: return null
                h = hp.first; p = hp.second
            }
            val m = method.lowercase()
            if (m !in SS_METHODS) return null
            return Node("ss", h, p, pass, mapOf("method" to m, "net" to "tcp", "security" to "none"), l)
        }
    }
}
