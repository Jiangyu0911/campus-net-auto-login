package com.gjq.campuslogin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 一次完整的"检查 + 必要时登录"。
 *
 * 关键设计：**不使用前台服务**，所以正常情况下手机上不会有任何通知。
 * 只有在"登录失败"这种真的需要人管的时候，才用普通通知提醒一次（可划掉、可关）。
 */
object LoginOnce {

    private const val CHANNEL_WARN = "campus_guard"
    private const val NOTI_ID = 1001

    /** 同步执行，调用方负责放在后台线程 */
    fun run(ctx: Context, force: Boolean = false): String {
        val prefs = Prefs(ctx)
        try {
            if (!prefs.autoEnabled && !force) {
                prefs.lastStatus = "自动登录已关闭"
                GuardAlarm.cancel(ctx)
                clearWarn(ctx)
                return "自动登录已关闭"
            }

            // 第一步只读系统状态：没连 WiFi 就彻底休息，一个请求都不发
            if (!CampusNet.isOnWifi(ctx)) {
                prefs.onCampusHint = false
                prefs.lastStatus = "未连接 WiFi"
                CampusWidget.push(ctx, CampusWidget.S_IDLE, "不在线", "")
                GuardAlarm.scheduleAway(ctx)
                clearWarn(ctx)
                return "不在校园网"
            }

            // 连着 WiFi 才去探门户
            if (!CampusNet.isCampus(ctx, prefs)) {
                prefs.onCampusHint = false
                prefs.lastStatus = "不在校园网"
                CampusWidget.push(ctx, CampusWidget.S_IDLE, "不在线", "")
                GuardAlarm.scheduleAway(ctx)
                clearWarn(ctx)
                return "不在校园网"
            }
            prefs.onCampusHint = true
            GuardAlarm.scheduleCampus(ctx)

            // 已经在线上，什么都不用做
            if (PortalClient.isOnline(ctx)) {
                prefs.lastStatus = "在线 ✓"
                CampusWidget.push(ctx, CampusWidget.S_OK, "在线", "")
                clearWarn(ctx)
                return "已在线"
            }

            prefs.lastStatus = "正在登录…"
            CampusWidget.push(ctx, CampusWidget.S_WORK, "连接中", "")

            var r = PortalClient.login(ctx, prefs)
            if (!r.ok && r.title.contains("令牌")) {
                Thread.sleep(1500)
                r = PortalClient.login(ctx, prefs)
            }

            return if (r.ok) {
                prefs.lastStatus = "登录成功 ✓ ${r.title}"
                LogStore.add(ctx, "登录成功：${r.title}")
                CampusWidget.push(ctx, CampusWidget.S_OK, "在线", "")
                clearWarn(ctx)
                "登录成功"
            } else {
                prefs.lastStatus = "登录失败：${r.title}"
                LogStore.add(ctx, "登录失败：${r.title} | ${r.raw.take(300)}")
                CampusWidget.push(ctx, CampusWidget.S_WARN, "不在线", "")
                warn(ctx, "登录失败：${r.title}")
                "登录失败：${r.title}"
            }
        } catch (t: Throwable) {
            prefs.lastStatus = "异常：${t.message}"
            LogStore.add(ctx, "异常：${t.javaClass.simpleName} ${t.message}")
            CampusWidget.push(ctx, CampusWidget.S_WARN, "不在线", "")
            warn(ctx, "${t.javaClass.simpleName}：${t.message ?: "未知错误"}")
            return "异常：${t.message}"
        }
    }

    // ------------------------------------------------------------------ 通知

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_WARN) != null) return
        val ch = NotificationChannel(CHANNEL_WARN, "校园网异常提醒", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "只在登录失败/掉线时提醒；关掉通知后不会出现任何提示"
            setShowBadge(true)
        }
        nm.createNotificationChannel(ch)
    }

    /** 只有"需要人管"的失败才发，且用户可以随时关掉 */
    private fun warn(ctx: Context, text: String) {
        if (!Prefs(ctx).notifyOn) {
            clearWarn(ctx)
            return
        }
        ensureChannel(ctx)
        val pi = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(ctx, CHANNEL_WARN)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(ctx)
        }
        val n = builder
            .setSmallIcon(R.drawable.ic_stat_err)
            .setContentTitle("校园网登录失败")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.notify(NOTI_ID, n) }
    }

    fun clearWarn(ctx: Context) {
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTI_ID) }
    }
}
