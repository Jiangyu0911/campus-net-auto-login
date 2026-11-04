package com.gjq.campuslogin

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var etAccount: EditText
    private lateinit var etPassword: EditText
    private lateinit var etSuffix: EditText
    private lateinit var etPortal: EditText
    private lateinit var etMac: EditText
    private lateinit var tvStatus: TextView
    private lateinit var btnSpeed: Button
    private lateinit var btnNotifyMode: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(buildUi())
        askNotificationPermission()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    // ---------------------------------------------------------------- 界面

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun title(t: String, size: Float, color: String): TextView =
        TextView(this).apply {
            text = t
            textSize = size
            setTextColor(Color.parseColor(color))
        }

    private fun caption(t: String): TextView =
        TextView(this).apply {
            text = t
            textSize = 13f
            setTextColor(Color.parseColor("#666666"))
            setPadding(0, dp(4), 0, dp(6))
        }

    private fun label(t: String): TextView =
        TextView(this).apply {
            text = t
            textSize = 13f
            setTextColor(Color.parseColor("#444444"))
            setPadding(0, dp(12), 0, dp(4))
        }

    private fun field(value: String, hint: String, password: Boolean = false): EditText =
        EditText(this).apply {
            setText(value)
            this.hint = hint
            textSize = 16f
            inputType = if (password)
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else
                InputType.TYPE_CLASS_TEXT
        }

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(26), dp(20), dp(26))
        }

        col.addView(title("校园网自动登录", 24f, "#0D47A1"))
        col.addView(caption("只在校园网内工作：绿✓=已连接，红✕=有问题；离开校园网自动停止，不占后台"))

        col.addView(label("学号 / 工号"))
        etAccount = field(prefs.account, "例如 20230000000")
        col.addView(etAccount)

        col.addView(label("密码"))
        etPassword = field(prefs.password, "校园网密码", password = true)
        col.addView(etPassword)

        col.addView(label("运营商后缀（一般留空）"))
        etSuffix = field(prefs.suffix, "留空即可")
        col.addView(etSuffix)

        col.addView(label("门户地址"))
        etPortal = field(prefs.portal, "10.10.31.5")
        col.addView(etPortal)

        col.addView(label("MAC 地址（可留空，自动尝试）"))
        etMac = field(prefs.manualMac, "留空则自动获取，失败再手填 12 位")
        col.addView(etMac)

        val btnSave = Button(this).apply { text = "保存并开启守护" }
        btnSave.setOnClickListener { saveAndStart() }
        col.addView(btnSave)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val btnTest = Button(this).apply { text = "立即测试" }
        btnTest.setOnClickListener { testNow() }
        val btnStop = Button(this).apply { text = "停止守护" }
        btnStop.setOnClickListener { stopGuard() }
        row.addView(btnTest, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(btnStop, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(row)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnLog = Button(this).apply { text = "查看日志" }
        btnLog.setOnClickListener { showLog() }
        val btnClear = Button(this).apply { text = "清空日志" }
        btnClear.setOnClickListener {
            LogStore.clear(this)
            toast("日志已清空")
        }
        row2.addView(btnLog, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(btnClear, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(row2)

        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSweep = Button(this).apply { text = "逐个试后缀" }
        btnSweep.setOnClickListener { sweepSuffix() }
        val btnDiag = Button(this).apply { text = "诊断" }
        btnDiag.setOnClickListener { diagnose() }
        row3.addView(btnSweep, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row3.addView(btnDiag, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(row3)

        val row4 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnSpeed = Button(this).apply { text = "开启网速通知" }
        btnSpeed.setOnClickListener { toggleSpeed() }
        val btnResetTraffic = Button(this).apply { text = "清零统计" }
        btnResetTraffic.setOnClickListener { resetTrafficStats() }
        row4.addView(btnSpeed, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row4.addView(btnResetTraffic, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(row4)

        btnNotifyMode = Button(this).apply {
            text = "通知：仅在异常时提醒"
            setOnClickListener { toggleNotifyMode() }
        }
        col.addView(btnNotifyMode)
        col.addView(caption("桌面小组件：长按桌面空白 → 小组件 → 选「校园网状态」拖出来，可自由拉伸；点「连接」一键登录"))

        val btnMuteAll = Button(this).apply {
            text = "一键关闭全部通知"
            setOnClickListener { muteAllNotifications() }
        }
        col.addView(btnMuteAll)

        tvStatus = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(18), 0, 0)
            setTextColor(Color.parseColor("#222222"))
            typeface = Typeface.MONOSPACE
        }
        col.addView(tvStatus)

        return ScrollView(this).apply { addView(col) }
    }

    // ---------------------------------------------------------------- 动作

    private fun saveFields() {
        prefs.account = etAccount.text.toString()
        prefs.password = etPassword.text.toString()
        prefs.suffix = etSuffix.text.toString()
        prefs.portal = etPortal.text.toString()
        prefs.manualMac = etMac.text.toString()
    }

    private fun saveAndStart() {
        if (etAccount.text.toString().trim().isEmpty() ||
            etPassword.text.toString().isEmpty()
        ) {
            toast("请先填写账号和密码")
            return
        }
        saveFields()
        prefs.autoEnabled = true
        runCatching { LoginService.start(this) }
            .onFailure { toast("启动失败：${it.message}") }
        toast("守护已开启")
        refreshStatus()
    }

    private fun stopGuard() {
        prefs.autoEnabled = false
        LoginService.stop(this)
        toast("守护已停止")
        refreshStatus()
    }

    private fun testNow() {
        saveFields()
        tvStatus.text = "正在测试…"
        Thread {
            val result = PortalClient.login(this, prefs)
            runOnUiThread {
                tvStatus.text = (if (result.ok) "✓ " else "✗ ") + result.title
                AlertDialog.Builder(this)
                    .setTitle(if (result.ok) "登录成功" else "登录失败")
                    .setMessage(result.title + "\n\n" + result.raw.take(500))
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }.start()
    }

    /** 依次尝试常见后缀，命中即停，避免无意义地反复打门户 */
    private fun sweepSuffix() {
        saveFields()
        val candidates = listOf("", "@unicom", "@lt", "@dx", "@telecom", "@cmcc")
        tvStatus.text = "正在逐个尝试后缀…"
        Thread {
            val sb = StringBuilder()
            var hit: String? = null
            for (s in candidates) {
                val label = if (s.isEmpty()) "（无后缀）" else s
                val r = PortalClient.login(this, prefs, s)
                val mark = if (r.ok) "✓" else "✗"
                sb.append("$label  $mark  ${r.title}\n")
                if (r.ok) {
                    hit = s
                    break
                }
                Thread.sleep(2500)
            }
            val success = hit
            runOnUiThread {
                if (success != null) {
                    prefs.suffix = success
                    etSuffix.setText(success)
                    sb.append("\n✅ 成功后缀：「").append(if (success.isEmpty()) "无" else success).append("」已自动填入")
                    tvStatus.text = "登录成功 ✓"
                } else {
                    sb.append("\n❌ 以上后缀全部失败")
                    tvStatus.text = "全部后缀都失败"
                }
                AlertDialog.Builder(this)
                    .setTitle("后缀探测结果")
                    .setMessage(sb.toString())
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }.start()
    }

    private fun diagnose() {
        saveFields()
        tvStatus.text = "正在诊断…"
        Thread {
            val info = PortalClient.diagnose(this, prefs)
            runOnUiThread {
                tvStatus.text = "诊断完成"
                AlertDialog.Builder(this)
                    .setTitle("诊断信息")
                    .setMessage(info)
                    .setPositiveButton("关闭", null)
                    .show()
            }
        }.start()
    }

    private fun toggleSpeed() {
        prefs.speedEnabled = !prefs.speedEnabled
        if (prefs.speedEnabled) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            runCatching { SpeedService.start(this) }
                .onFailure { toast("启动失败：${it.message}") }
            toast("网速通知已开启")
        } else {
            SpeedService.stop(this)
            toast("网速通知已关闭")
        }
        refreshStatus()
    }

    private fun resetTrafficStats() {
        prefs.resetTraffic()
        prefs.lastRawRx = 0L
        prefs.lastRawTx = 0L
        toast("统计已清零")
        refreshStatus()
    }

    /** 一键静音：守护通知 + 网速通知全关，状态只看桌面小组件 */
    private fun muteAllNotifications() {
        prefs.notifyOn = false
        prefs.speedEnabled = false
        runCatching { SpeedService.stop(this) }
        if (prefs.autoEnabled) runCatching { LoginService.start(this, force = false) }
        toast("已关闭全部通知；状态看桌面小组件，随时可再打开")
        refreshStatus()
    }

    /** 通知开关：正常时不打扰，只有出异常才提醒 */
    private fun toggleNotifyMode() {
        prefs.notifyOn = !prefs.notifyOn
        toast(if (prefs.notifyOn) "通知：仅在异常时提醒" else "通知：已关闭，状态看桌面小组件")
        // 立刻生效：让服务按新模式重发一次通知
        if (prefs.autoEnabled) runCatching { LoginService.start(this, force = false) }
        refreshStatus()
    }

    private fun showLog() {
        val text = LogStore.read(this).ifBlank { "（暂无日志）" }
        val tv = TextView(this).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val sv = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("运行日志")
            .setView(sv)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun refreshStatus() {
        // 顺手采一次样，保证回到前台时统计是最新的
        runCatching { Traffic.poll(prefs) }
        runCatching { CampusWidget.render(this) }
        val guard = if (prefs.autoEnabled) "开启" else "关闭"
        val watch = if (prefs.speedEnabled) "开启" else "关闭"
        val noti = if (prefs.notifyOn) "仅在异常时提醒" else "不显示（只看小组件）"
        tvStatus.text = buildString {
            append("守护状态：").append(guard).append("（仅校园网内运行）").append('\n')
            append("网速通知：").append(watch).append('\n')
            append("通知：").append(noti).append('\n')
            append("今日  ↓").append(Traffic.size(prefs.dayRx))
            append("  ↑").append(Traffic.size(prefs.dayTx)).append('\n')
            append("本月  ↓").append(Traffic.size(prefs.monthRx))
            append("  ↑").append(Traffic.size(prefs.monthTx)).append('\n')
            append("累计  ↓").append(Traffic.size(prefs.totalRx))
            append("  ↑").append(Traffic.size(prefs.totalTx)).append('\n')
            append("————  \n")
            append(prefs.lastStatus)
        }
        btnSpeed.text = if (prefs.speedEnabled) "关闭网速通知" else "开启网速通知"
        btnNotifyMode.text =
            if (prefs.notifyOn) "通知：仅在异常时提醒" else "通知：不显示（只看小组件）"
    }

    // ---------------------------------------------------------------- 权限 / 杂项

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
