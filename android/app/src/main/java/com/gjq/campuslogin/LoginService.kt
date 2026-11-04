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
 * 通知策略（默认"连上后自动清除"）：
 *  - 连上 / 重连成功 → 一条"已连接"通知，12 秒后自动消失
 *  - 断网 / 掉线 / 运行异常 → 一条警告通知，20 秒后自动消失
 *  - 登录失败 → 转前台常驻，直到下次登录成功（问题没解决就一直提示）
 *
 * 撤下前台后服务仍在后台跑，靠 START_STICKY + 10 分钟心跳闹钟续命。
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
        // 只有"用户/开机主动启动"才立刻亮出通知；系统重启(sticky)和心跳闹钟都静默
        val showNow = intent != null && !intent.getBooleanExtra(EXTRA_QUIET, false)
        if (showNow) ensureForeground("守护已启动，正在检查…")

        registerNetworkCallback()
        GuardAlarm.schedule(this)

        main.removeCallbacks(tick)
        main.postDelayed(tick, 3000L)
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
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 网络监听

    private fun registerNetworkCallback() {
        if (callback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                LogStore.add(this@LoginService, "检测到网络可用，2 秒后检查")
                main.postDelayed({ checkNetwork() }, 2000L)
            }

            override fun onLost(network: Network) {
                val wasConnected = connected
                connected = false
                prefs.lastStatus = "网络已断开，等待重连"
                if (wasConnected) {
                    LogStore.add(this@LoginService, "网络断开")
                    notifyEvent("⚠ 校园网已断开", "网络连接已断开，正在等待重连…", WARN_MS)
                }
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
            callback = cb
        }
    }

    // ------------------------------------------------------------------ 核心流程

    private fun checkNetwork() {
        if (busy) return
        busy = true
        val ctx = this

        worker.execute {
            try {
                if (!prefs.autoEnabled) {
                    setStatus("自动登录已关闭")
                    return@execute
                }

                if (PortalClient.isOnline(ctx)) {
                    setStatus("已联网 ✓")
                    onConnected("已在线")
                    return@execute
                }

                // 曾经连上、现在检测不通 = 掉线（被踢/认证过期）
                val dropped = connected
                connected = false

                if (dropped) {
                    LogStore.add(ctx, "已连上但检测到掉线，重新登录")
                    setStatus("掉线，正在重新登录…")
                    notifyEvent("⚠ 校园网已断开", "认证失效，正在重新登录…", WARN_MS)
                } else {
                    LogStore.add(ctx, "未认证，开始登录")
                    setStatus("正在登录…")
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
                    onConnected(if (dropped) "已重新连接" else "登录成功")
                } else {
                    LogStore.add(ctx, "登录失败：${result.title} | ${result.raw.take(300)}")
                    setStatus("登录失败：${result.title}")
                    // 失败是"需要人管"的状态，转常驻，别让它自动消失
                    main.post { ensureForeground("登录失败：${result.title}") }
                }
            } catch (t: Throwable) {
                LogStore.add(ctx, "异常：${t.javaClass.simpleName} ${t.message}")
                setStatus("异常：${t.message}")
                notifyEvent(
                    "⚠ 自动登录异常",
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
        notifyEvent("✓ 校园网已连接", "$reason · $stamp", OK_MS)
    }

    /** 统一出口：常驻模式改写常驻通知，自动清除模式发一次性通知 */
    private fun notifyEvent(title: String, text: String, clearAfterMs: Long) {
        main.post {
            if (prefs.keepForeground) {
                ensureForeground(text)
            } else {
                showTransient(title, text, clearAfterMs)
            }
        }
    }

    private fun setStatus(text: String) {
        prefs.lastStatus = text
    }

    // ------------------------------------------------------------------ 通知

    /** 常驻（前台服务），用于登录中 / 登录失败 */
    private fun ensureForeground(text: String) {
        val n = buildNotification("校园网自动登录", text, ongoing = true)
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
    private fun showTransient(title: String, text: String, clearAfterMs: Long) {
        if (foreground) {
            stopForeground(STOP_FOREGROUND_DETACH)
            foreground = false
        }
        val n = buildNotification(title, text, ongoing = false, autoClearMs = clearAfterMs)
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "校园网守护",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "登录状态提示（连接成功/断开后会自行消失）"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(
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
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder.setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(pi)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)

        if (autoClearMs > 0L) builder.setTimeoutAfter(autoClearMs)
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "campus_guard"
        private const val NOTIFICATION_ID = 1001
        private const val INTERVAL_MS = 5 * 60 * 1000L

        /** 连上后的通知停留多久自动消失 */
        private const val OK_MS = 12_000L

        /** 断开 / 异常通知停留多久 */
        private const val WARN_MS = 20_000L

        const val EXTRA_QUIET = "quiet"

        fun start(ctx: Context) {
            val i = Intent(ctx, LoginService::class.java)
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

        fun stop(ctx: Context) {
            GuardAlarm.cancel(ctx)
            ctx.stopService(Intent(ctx, LoginService::class.java))
        }
    }
}
