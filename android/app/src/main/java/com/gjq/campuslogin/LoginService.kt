package com.gjq.campuslogin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 守护服务。
 *
 * 只在校园网里工作：不在校园网（没连 WiFi，或门户 10.10.31.5 不可达）时
 * 立即自我了断 —— 不检测、不轮询、不留通知、不占后台。
 *
 * 通知图标带状态：
 *  - 正常：绿色 ✓（Status.OK）
 *  - 处理中：琥珀色 ⚠；异常：红色 ✕（WORKING / WARN）
 * 状态栏图标本身被系统统一染成单色，所以这里同时用"形状 + setColor + 标题符号"
 * 三种方式区分，一眼能看出好坏。
 */
class LoginService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** 当前是否处于前台服务状态（决定用不用 stopForeground 摘掉通知） */
    private var foreground = false

    /** 上一次检查是否已联网，用于判断"断→连"和"连→断"的转变 */
    @Volatile
    private var connected = false

    @Volatile
    private var busy = false

    @Volatile
    private var stopping = false

    private val tick = object : Runnable {
        override fun run() {
            checkNetwork()
            main.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopping = false
        // 只有"用户/开机主动启动"才立刻亮出通知；系统重启(sticky)和心跳唤醒都静默
        // 只有"用户/开机主动启动"且开了常驻图标，才立刻亮出通知；其余静默
        val showNow = intent != null && !intent.getBooleanExtra(EXTRA_QUIET, false)
        val force = intent != null && intent.getBooleanExtra(EXTRA_FORCE, false)
        if (showNow && prefs.notifyAlways) ensureForeground(State.WORKING, "守护已启动，正在检查…")
        if (force) CampusWidget.push(this, CampusWidget.S_WORK, "正在连接…", "正在检查校园网")

        registerNetworkCallback()
        GuardAlarm.schedule(this)

        main.removeCallbacks(tick)
        main.postDelayed(tick, if (force) 300L else 1500L)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        main.removeCallbacks(tick)
        callback?.let {
            runCatching {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            }
        }
        callback = null
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 网络监听

    private fun registerNetworkCallback() {
        if (callback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                LogStore.add(this@LoginService, "网络可用，稍后检查")
                main.postDelayed({ checkNetwork() }, 1500L)
            }

            override fun onLost(network: Network) {
                val wasConnected = connected
                connected = false
                prefs.lastStatus = "网络已断开"
                if (wasConnected) {
                    LogStore.add(this@LoginService, "网络断开")
                    notifyEvent(State.WARN, "❌ 校园网已断开", "网络连接已断开", WARN_MS)
                }
                // 稍等几秒再判一次：如果是 WiFi 抖动/漫游，会自己恢复；
                // 真离开了校园网，checkNetwork 里的门禁会把服务停掉。
                main.postDelayed({ checkNetwork() }, 3000L)
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
            callback = cb
        }
    }

    // ------------------------------------------------------------------ 核心流程

    private fun checkNetwork() {
        if (busy || stopping) return
        busy = true
        val ctx = this

        worker.execute {
            try {
                if (stopping) return@execute
                if (!prefs.autoEnabled) {
                    setStatus("自动登录已关闭")
                    pauseSelf()
                    return@execute
                }

                // ---- 门禁：不在校园网就什么都不做 ----
                if (!CampusNet.isCampus(ctx, prefs)) {
                    LogStore.add(ctx, "不在校园网，暂停守护")
                    setStatus("不在校园网，已暂停")
                    CampusWidget.push(ctx, CampusWidget.S_IDLE, "不在校园网", "只在校园网内工作")
                    pauseSelf()
                    return@execute
                }

                if (PortalClient.isOnline(ctx)) {
                    setStatus("已联网 ✓")
                    CampusWidget.push(ctx, CampusWidget.S_OK, "已连接", "✓ 在线")
                    onConnected("已在线")
                    return@execute
                }

                // 曾经连上、现在检测不通 = 掉线（被踢/认证过期）
                val dropped = connected
                connected = false

                if (dropped) {
                    LogStore.add(ctx, "已连上但检测到掉线，重新登录")
                    setStatus("掉线，正在重新登录…")
                    CampusWidget.push(ctx, CampusWidget.S_WORK, "正在重连…", "认证失效")
                    notifyEvent(State.WORKING, "⚠️ 认证失效", "正在重新登录…", WARN_MS)
                } else {
                    LogStore.add(ctx, "未认证，开始登录")
                    setStatus("正在登录…")
                    CampusWidget.push(ctx, CampusWidget.S_WORK, "正在登录…", prefs.account)
                    notifyEvent(State.WORKING, "正在登录…", "正在向门户提交认证", WORKING_MS)
                }

                var result = PortalClient.login(ctx, prefs)

                // 令牌过期是常见抖动，等 1.5 秒换新令牌重试一次
                if (!result.ok && result.title.contains("令牌")) {
                    Thread.sleep(1500)
                    result = PortalClient.login(ctx, prefs)
                }

                if (result.ok) {
                    LogStore.add(ctx, "登录成功：${result.title}")
                    setStatus("登录成功 ✓ ${result.title}")
                    CampusWidget.push(ctx, CampusWidget.S_OK, "已连接", "✓ 登录成功")
                    onConnected(if (dropped) "已重新连接" else "登录成功")
                } else {
                    LogStore.add(ctx, "登录失败：${result.title} | ${result.raw.take(300)}")
                    setStatus("登录失败：${result.title}")
                    CampusWidget.push(ctx, CampusWidget.S_WARN, "未连接", result.title)
                    // 失败是"需要人管"的状态，常驻红图标直到下次成功
                    notifyEvent(State.WARN, "❌ 登录失败：${result.title}", "点开查看日志", 0L)
                }
            } catch (t: Throwable) {
                LogStore.add(ctx, "异常：${t.javaClass.simpleName} ${t.message}")
                setStatus("异常：${t.message}")
                CampusWidget.push(
                    ctx, CampusWidget.S_WARN, "运行异常",
                    "${t.javaClass.simpleName}：${t.message ?: "未知错误"}"
                )
                notifyEvent(
                    State.WARN,
                    "❌ 自动登录异常",
                    "${t.javaClass.simpleName}：${t.message ?: "未知错误"}",
                    WARN_MS
                )
            } finally {
                busy = false
            }
        }
    }

    /** 只在"断→连"的那一次发通知，避免每轮检查都弹新的 */
    private fun onConnected(reason: String) {
        if (connected) return
        connected = true
        val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        notifyEvent(State.OK, "✅ 校园网已连接", "$reason · $stamp", OK_MS)
    }

    /**
     * 统一出口。
     * - stateIcon = 常驻（默认）：直接改写常驻通知，图标即为当前状态
     * - stateIcon = 关闭：只有出问题时提示，正常时静静消失
     * - clearAfterMs = 0 表示"这是需要人管的问题"，一直显示
     */
    private fun notifyEvent(state: State, title: String, text: String, clearAfterMs: Long) {
        main.post {
            if (stopping) return@post
            // 静默模式（0）：通知整体隐藏，状态只看桌面小组件
            if (!prefs.notifyOn) {
                ensureForeground(state, "$title｜$text")
                return@post
            }
            if (prefs.notifyAlways) {
                // 常驻模式：任何状态都改写同一枚图标
                ensureForeground(state, "$title｜$text")
                return@post
            }
            // 仅异常模式：处理中不打扰（否则会一直挂着"检测中"），
            // 需要人管的问题常驻，其余（连上/断开）短暂提示后自动消失
            when {
                state == State.WORKING -> Unit
                clearAfterMs == 0L -> ensureForeground(state, "$title｜$text")
                else -> showTransient(state, title, text, clearAfterMs)
            }
        }
    }

    private fun setStatus(text: String) {
        prefs.lastStatus = text
    }

    /** 离开校园网 / 关掉自动登录：撤掉通知、停掉服务，但保留心跳闹钟 */
    private fun pauseSelf() {
        if (stopping) return
        stopping = true
        main.post {
            main.removeCallbacks(tick)
            runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            foreground = false
            runCatching { SpeedService.stop(this) }
            stopSelf()
        }
    }

    // ------------------------------------------------------------------ 通知

    /** 常驻（前台服务）：图标即状态 */
    private fun ensureForeground(state: State, text: String) {
        val n = buildNotification(state, "校园网自动登录", text, ongoing = true)
        runCatching {
            if (!foreground) {
                startForeground(NOTIFICATION_ID, n)
                foreground = true
            } else {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
            }
        }
    }

    /** 一次性通知：摘掉前台状态，几秒后自动消失，也能被手动划掉 */
    private fun showTransient(state: State, title: String, text: String, clearAfterMs: Long) {
        if (foreground) {
            stopForeground(STOP_FOREGROUND_DETACH)
            foreground = false
        }
        val n = buildNotification(state, title, text, ongoing = false, autoClearMs = clearAfterMs)
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "校园网状态",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "守护状态提示：绿色✓=正常，红色✕=异常"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)

            // 关掉通知时用的静默通道：前台服务必须有通知，但这条用户看不到
            val silent = NotificationChannel(
                CHANNEL_SILENT,
                "校园网状态（静默）",
                NotificationManager.IMPORTANCE_NONE
            ).apply {
                description = "关闭通知时使用：只在桌面小组件里看状态"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
                setShowBadge(false)
            }
            nm.createNotificationChannel(silent)
        }
    }

    private fun buildNotification(
        state: State,
        title: String,
        text: String,
        ongoing: Boolean,
        autoClearMs: Long = 0L
    ): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, if (prefs.notifyOn) CHANNEL_ID else CHANNEL_SILENT)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val (icon, color) = when (state) {
            State.OK -> R.drawable.ic_stat_ok to COLOR_OK
            State.WORKING -> R.drawable.ic_stat_warn to COLOR_WORKING
            State.WARN -> R.drawable.ic_stat_err to COLOR_WARN
        }
        builder.setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(icon)
            .setColor(color)
            .setContentIntent(pi)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        @Suppress("DEPRECATION")
        builder.setPriority(Notification.PRIORITY_LOW)
        // 让整条通知按状态染色：支持的 ROM 上下拉就是绿/琥珀/红，不支持则无副作用
        builder.setColorized(true)
        if (autoClearMs > 0L) builder.setTimeoutAfter(autoClearMs)
        return builder.build()
    }

    /** 通知的三种状态：正常、处理中、异常 */
    private enum class State { OK, WORKING, WARN }

    companion object {
        private const val CHANNEL_ID = "campus_guard"
        private const val CHANNEL_SILENT = "campus_guard_silent"
        private const val NOTIFICATION_ID = 1001
        private const val INTERVAL_MS = 5 * 60 * 1000L

        /** 连上后的通知停留多久自动消失 */
        private const val OK_MS = 12_000L

        /** 断开 / 异常通知停留多久 */
        private const val WARN_MS = 20_000L

        /** "正在登录…"停留多久 */
        private const val WORKING_MS = 15_000L

        /** 状态图标颜色 */
        private const val COLOR_OK = 0xFF2E7D32.toInt()
        private const val COLOR_WORKING = 0xFFF9A825.toInt()
        private const val COLOR_WARN = 0xFFC62828.toInt()

        const val EXTRA_QUIET = "quiet"
        const val EXTRA_FORCE = "force"

        fun start(ctx: Context, force: Boolean = false) {
            val i = Intent(ctx, LoginService::class.java)
            if (force) i.putExtra(EXTRA_FORCE, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        /** 心跳唤醒：不亮通知，只在需要登录时才转前台 */
        fun startQuiet(ctx: Context) {
            runCatching {
                ctx.startService(Intent(ctx, LoginService::class.java).putExtra(EXTRA_QUIET, true))
            }
        }

        /** 暂停（离开校园网）：停服务但保留心跳，回到校园网会自动再起 */
        fun pause(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, LoginService::class.java)) }
        }

        /** 彻底停止（用户手动关闭）：连心跳一起取消 */
        fun stop(ctx: Context) {
            GuardAlarm.cancel(ctx)
            pause(ctx)
        }
    }
}
