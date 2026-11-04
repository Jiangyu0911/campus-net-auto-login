package com.gjq.campuslogin

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 校园网"到场"检测器。省电是这里的第一原则：
 *
 * 触发来源：
 *  - 系统网络变化广播（CONNECTIVITY_CHANGE / WIFI_STATE_CHANGE）—— 连上 WiFi 时立即响应
 *  - 心跳闹钟 —— 兜底：在校园网每 5 分钟，**不在校园网时每 30 分钟且不唤醒设备**
 *
 * 每次先花 0 成本判断"有没有连 WiFi"：
 *  - 没连 WiFi：直接停掉一切，只把心跳拉长到 30 分钟，不发任何网络请求
 *  - 连了 WiFi：才去探一次门户；在校园网→拉起守护，不在→停掉并拉长心跳
 */
class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (!prefs.autoEnabled) {
            LoginService.stop(context)
            GuardAlarm.cancel(context)
            return
        }

        // 广播里做网络探测必须异步，否则会卡住主线程
        val pending = goAsync()
        Thread {
            try {
                // 第一步只读系统状态，几乎零成本：没连 WiFi 就彻底休息
                if (!CampusNet.isOnWifi(context)) {
                    prefs.onCampusHint = false
                    LoginService.pause(context)
                    SpeedService.stop(context)
                    GuardAlarm.scheduleAway(context)
                    return@Thread
                }

                if (CampusNet.isCampus(context, prefs)) {
                    prefs.onCampusHint = true
                    LoginService.startQuiet(context)
                    if (prefs.speedEnabled) runCatching { SpeedService.start(context) }
                    GuardAlarm.scheduleCampus(context)
                } else {
                    // 连着 WiFi 但不是校园网（家里/宿舍路由器）：停服务，心跳拉长
                    prefs.onCampusHint = false
                    LoginService.pause(context)
                    SpeedService.stop(context)
                    GuardAlarm.scheduleAway(context)
                }
            } catch (_: Throwable) {
                // 探测失败就当不在校园网，下一次心跳再说
            } finally {
                runCatching { pending.finish() }
            }
        }.start()
    }
}

object GuardAlarm {

    private const val REQUEST_CODE = 2001

    /** 在校园网：5 分钟一次，用 RTC_WAKEUP 保证熄屏后也能保活 */
    const val CAMPUS_MS = 5 * 60 * 1000L

    /** 不在校园网：30 分钟一次，且用 RTC（不唤醒设备），只在设备本来就醒着时才跑 */
    const val AWAY_MS = 30 * 60 * 1000L

    private fun pending(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx,
            REQUEST_CODE,
            Intent(ctx, GuardReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** 在校园网：短心跳 + 可唤醒（登录掉线要尽快补回来） */
    fun scheduleCampus(ctx: Context) {
        schedule(ctx, CAMPUS_MS, AlarmManager.RTC_WAKEUP)
    }

    /** 不在校园网：长心跳 + 不唤醒（离开校园网时几乎不耗电） */
    fun scheduleAway(ctx: Context) {
        schedule(ctx, AWAY_MS, AlarmManager.RTC)
    }

    /** 兼容旧调用：按上次记录决定用哪种节奏 */
    fun schedule(ctx: Context) {
        if (Prefs(ctx).onCampusHint) scheduleCampus(ctx) else scheduleAway(ctx)
    }

    private fun schedule(ctx: Context, intervalMs: Long, type: Int) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        runCatching {
            am.setInexactRepeating(
                type,
                System.currentTimeMillis() + intervalMs,
                intervalMs,
                pending(ctx)
            )
        }
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(pending(ctx)) }
    }
}
