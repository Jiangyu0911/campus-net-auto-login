package com.gjq.campuslogin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/**
 * 常驻通知显示实时网速 + 累计流量。
 *
 * 采样口径：设备全部流量的累计字节（TrafficStats.getTotalRxBytes），
 * 用相邻两次采样的差值 / 时间 得到速度；统计写入见 [Traffic.poll]。
 */
class SpeedService : Service() {

    companion object {
        private const val CHANNEL_ID = "speed"
        private const val CHANNEL_SILENT = "speed_silent"
        private const val NOTI_ID = 0x5311

        /** 亮屏时每秒刷新 */
        private const val INTERVAL_SCREEN_ON = 1000L

        /** 息屏时降到 10 秒，省电（小组件灭屏时也没人看） */
        private const val INTERVAL_SCREEN_OFF = 10_000L

        fun start(ctx: Context) {
            val i = Intent(ctx, SpeedService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, SpeedService::class.java))
        }
    }

    private lateinit var prefs: Prefs
    private val handler = Handler(Looper.getMainLooper())

    private var prevRx = 0L
    private var prevTx = 0L
    private var prevAt = 0L
    private var speedRx = 0L
    private var speedTx = 0L

    /** 每 N 次采样检查一次是否还连着 WiFi，避免离开校园网后还占着后台 */
    private var gateTick = 0

    /** 小组件不需要每秒刷新，每 3 秒推一次就够 */
    private var widgetTick = 0

    private val ticker = object : Runnable {
        override fun run() {
            sample()
            if (!prefs.speedEnabled) return
            val pm = getSystemService(PowerManager::class.java)
            val awake = pm?.isInteractive ?: true
            handler.postDelayed(this, if (awake) INTERVAL_SCREEN_ON else INTERVAL_SCREEN_OFF)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        ensureChannel()
        startForeground(
            NOTI_ID,
            buildNotification(
                title = "↓ 0 B/s    ↑ 0 B/s",
                text = "正在采样…"
            )
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!prefs.speedEnabled) {
            shutdown()
            return START_NOT_STICKY
        }
        // 重置基准，避免把服务停止期间的流量算成一瞬间的高速
        prevAt = 0L
        prevRx = 0L
        prevTx = 0L
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- 采样

    private fun sample() {
        if (!prefs.speedEnabled) {
            shutdown()
            return
        }
        // 离开 WiFi 就没有"校园网"可言了，直接收工（由守护/心跳在回到校园网时重新拉起）
        if (++gateTick % 15 == 0 && !CampusNet.isOnWifi(this)) {
            shutdown()
            return
        }

        val cur = Traffic.poll(prefs)
        val now = SystemClock.elapsedRealtime()

        if (prevAt > 0L) {
            val dt = (now - prevAt).coerceAtLeast(1L) / 1000.0
            if (prevRx > 0L && cur.rx >= prevRx) {
                speedRx = ((cur.rx - prevRx) / dt).toLong()
            }
            if (prevTx > 0L && cur.tx >= prevTx) {
                speedTx = ((cur.tx - prevTx) / dt).toLong()
            }
        }
        prevRx = cur.rx
        prevTx = cur.tx
        prevAt = now

        val text = "今日 ↓${Traffic.size(prefs.dayRx)}  ↑${Traffic.size(prefs.dayTx)}" +
                "    本月 ↓${Traffic.size(prefs.monthRx)}"
        val n = buildNotification(
            title = "↓ ${Traffic.speed(speedRx)}    ↑ ${Traffic.speed(speedTx)}",
            text = text
        )
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTI_ID, n)
        }
        // 桌面小组件：每 3 秒同步一次实时速度
        if (++widgetTick % 3 == 0) {
            runCatching {
                CampusWidget.pushSpeed(
                    this,
                    "↓${Traffic.speed(speedRx)} ↑${Traffic.speed(speedTx)}"
                )
            }
        }
    }

    private fun shutdown() {
        handler.removeCallbacksAndMessages(null)
        runCatching { CampusWidget.pushSpeed(this, "") }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------------------------------------------------------------- 通知

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "实时网速",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "在通知栏显示当前上下行速度与流量统计"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(CHANNEL_SILENT) == null) {
            val ch = NotificationChannel(
                CHANNEL_SILENT,
                "实时网速（静默）",
                NotificationManager.IMPORTANCE_NONE
            ).apply {
                description = "关闭通知时使用：速度只显示在桌面小组件"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, if (prefs.notifyOn) CHANNEL_ID else CHANNEL_SILENT)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b.setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(pi)
            .build()
    }
}
