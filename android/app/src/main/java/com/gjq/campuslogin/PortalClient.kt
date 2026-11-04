package com.gjq.campuslogin

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder

data class PortalResult(val ok: Boolean, val title: String, val raw: String = "")

private data class Resp(val code: Int, val body: String, val err: String)

object PortalClient {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** 抓包时浏览器用的就是 1；PC 端与路由器端都靠它登录成功 */
    private const val TERMINAL_TYPE = 1

    private val ONLINE_PROBES = listOf(
        "http://connect.rom.miui.com/generate_204",
        "http://www.gstatic.com/generate_204",
        "http://cp.cloudflare.com/generate_204"
    )

    /** 已经能上网？（只认 204，避免被门户劫持成 200 误判） */
    fun isOnline(ctx: Context): Boolean {
        val net = wifiNetworkOrNull(ctx)
        for (u in ONLINE_PROBES) {
            if (fetch(u, net, 4000, 4000).code == 204) return true
        }
        return false
    }

    /** 当前是否连着 WiFi（不区分是哪个网络） */
    fun onWifi(ctx: Context): Boolean = wifiNetworkOrNull(ctx) != null

    /**
     * 门户是否可达 —— 只用来判断"是不是在校园网里"，不做任何登录动作。
     * 校园网外的机器访问不到 10.10.31.5 这个私有地址，所以超时就等于"不在场"。
     */
    fun portalReachable(ctx: Context, p: Prefs, timeoutMs: Int = 2500): Boolean {
        val net = wifiNetworkOrNull(ctx) ?: return false
        val host = p.portal.trim().ifBlank { "10.10.31.5" }
        for (port in listOf(p.port, 801, 80).filter { it > 0 }.distinct()) {
            val r = fetch(
                "http://$host:$port/eportal/portal/page/loadConfig?program_index=",
                net, timeoutMs, timeoutMs + 1000
            )
            if (r.code in 200..399) return true
        }
        return false
    }

    fun login(ctx: Context, p: Prefs, suffixOverride: String? = null): PortalResult {
        val account = p.account.trim()
        if (account.isEmpty() || p.password.isEmpty()) {
            return PortalResult(false, "账号或密码为空，请先在 App 里填写")
        }
        val suffix = suffixOverride ?: p.suffix.trim()

        // 关键：把请求绑到 WiFi 网卡上。否则系统可能走流量卡，门户必然不可达。
        val net = wifiNetworkOrNull(ctx)
            ?: return PortalResult(false, "当前没有连接 WiFi（走流量时访问不到校园门户）")

        val ip = localIpOn(ctx, net)
            ?: return PortalResult(false, "WiFi 已连接但没拿到 IPv4 地址")

        val host = p.portal.trim().ifBlank { "10.10.31.5" }
        val ports = listOf(p.port, 801, 80).filter { it > 0 }.distinct()

        // 第一步：取一次性令牌 rcn
        var cfg: Resp? = null
        var usedPort = 0
        val tried = StringBuilder()
        for (port in ports) {
            val r = fetch("http://$host:$port/eportal/portal/page/loadConfig?program_index=", net, 6000, 9000)
            tried.append("$port:${if (r.err.isNotBlank()) r.err else "HTTP ${r.code}"}  ")
            if (r.code in 200..299 && r.body.isNotBlank()) {
                cfg = r
                usedPort = port
                break
            }
        }

        val cfgBody = cfg?.body
            ?: return PortalResult(false, "门户不可达 $host（${tried.toString().trim()}）")

        val rcn = Regex("\"rcn\"\\s*:\\s*\"([^\"]+)\"").find(cfgBody)?.groupValues?.get(1)
            ?: return PortalResult(
                false,
                "门户有响应但没有 rcn 令牌（不在校园网内？）",
                cfgBody.take(200)
            )

        val mac = resolveMac(p)
        LogStore.add(
            ctx,
            "尝试 账号=$account$suffix ip=$ip mac=$mac port=$usedPort tt=$TERMINAL_TYPE"
        )

        val query = buildString {
            append("login_method=1")
            append("&user_account=").append(enc(account + suffix))
            append("&user_password=").append(enc(p.password))
            append("&wlan_user_ip=").append(enc(ip))
            append("&wlan_user_ipv6=")
            append("&wlan_user_mac=").append(enc(mac))
            append("&wlan_ac_ip=&wlan_ac_name=")
            append("&jsVersion=4.1.3&terminal_type=").append(TERMINAL_TYPE)
            append("&lang=zh-cn")
            append("&is_page=1&is_page_new=1234")
            append("&rcn=").append(enc(rcn))
        }

        val resp = fetch("http://$host:$usedPort/eportal/portal/login?$query", net, 8000, 12000)
        if (resp.body.isBlank()) {
            return PortalResult(false, "登录请求失败（${resp.err.ifBlank { "HTTP ${resp.code}" }}）")
        }

        return classify(resp.body)
    }

    // ---------------------------------------------------------------- 解析响应

    private fun classify(raw: String): PortalResult {
        val msg = Regex("\"msg\"\\s*:\\s*\"([^\"]*)\"").find(raw)?.groupValues?.get(1) ?: ""
        return when {
            raw.contains("\"result\":1") ||
                raw.contains("\"ret_code\":2") ||
                raw.contains("\"ret_code\":\"2\"") ->
                PortalResult(true, if (msg.isBlank()) "登录成功" else msg, raw)

            raw.contains("已经在线") -> PortalResult(true, "已经在线，无需重复登录", raw)

            raw.contains("当前页面已超时") ->
                PortalResult(false, "会话令牌已过期（需重试）", raw)

            raw.contains("Radius") ->
                PortalResult(false, "账号或密码错误（Radius 拒绝）", raw)

            raw.contains("tips") ->
                PortalResult(false, "被上网策略拦截：${msg.ifBlank { "请查看日志" }}", raw)

            else -> PortalResult(false, if (msg.isBlank()) "未知响应" else msg, raw)
        }
    }

    // ---------------------------------------------------------------- 网络选择

    /** 找一块已连接的 WiFi 网卡；没有就返回 null。 */
    private fun wifiNetworkOrNull(ctx: Context): Network? = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.firstOrNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }.getOrNull()

    private fun localIpOn(ctx: Context, net: Network): String? = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val lp: LinkProperties = cm.getLinkProperties(net) ?: return@runCatching null
        lp.linkAddresses
            ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            ?.address?.hostAddress
    }.getOrNull()

    /**
     * Android 10+ 拿不到真实 WiFi MAC（系统返回 02:00:00:00:00:00），
     * 所以：手填优先 → 尝试 NetworkInterface → 兜底全零。
     */
    private fun resolveMac(p: Prefs): String {
        val manual = p.manualMac.trim().replace(":", "").uppercase()
        if (manual.length == 12) return manual

        val auto = runCatching {
            NetworkInterface.getNetworkInterfaces()
                ?.toList()
                ?.firstOrNull { it.name.equals("wlan0", true) }
                ?.hardwareAddress
                ?.joinToString("") { "%02X".format(it) }
        }.getOrNull()

        return if (!auto.isNullOrBlank() && auto != "000000000000") auto else "020000000000"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** 诊断：把"我到底发出去什么、对方回了什么"全部摊开，方便定位。 */
    fun diagnose(ctx: Context, p: Prefs): String {
        val sb = StringBuilder()
        val net = wifiNetworkOrNull(ctx)
        sb.append("WiFi 网卡：").append(if (net != null) "已连接" else "未连接").append('\n')
        val ip = if (net != null) localIpOn(ctx, net) else null
        sb.append("本机 IPv4：").append(ip ?: "-").append('\n')
        sb.append("发送 MAC：").append(resolveMac(p)).append('\n')
        sb.append("发送账号：").append(p.account.trim() + p.suffix.trim()).append('\n')
        sb.append("终端类型：terminal_type=").append(TERMINAL_TYPE).append('\n')
        sb.append("门户地址：").append(p.portal).append(':').append(p.port).append("\n\n")

        val host = p.portal.trim().ifBlank { "10.10.31.5" }
        for (port in listOf(p.port, 801, 80).filter { it > 0 }.distinct()) {
            val r = fetch(
                "http://$host:$port/eportal/portal/page/loadConfig?program_index=",
                net, 5000, 8000
            )
            sb.append("loadConfig :$port → ")
                .append(if (r.err.isNotBlank()) r.err else "HTTP ${r.code}").append('\n')
            if (r.body.isNotBlank()) {
                sb.append("    ").append(r.body.take(200)).append('\n')
                break
            }
        }
        return sb.toString()
    }

    /** 发请求。net 非空时强制走该网络（解决"流量抢走请求"的问题）。 */
    private fun fetch(url: String, net: Network?, connectMs: Int, readMs: Int): Resp {
        var conn: HttpURLConnection? = null
        return try {
            val u = URL(url)
            val raw = net?.openConnection(u) ?: u.openConnection()
            conn = (raw as HttpURLConnection).apply {
                connectTimeout = connectMs
                readTimeout = readMs
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            Resp(code, body, if (code in 200..299) "" else "HTTP $code")
        } catch (t: Throwable) {
            Resp(-1, "", "${t.javaClass.simpleName}: ${t.message ?: ""}".trim())
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
