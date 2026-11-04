package com.gjq.campuslogin

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 校园网"到场"检测器。
 *
 * 两种触发来源：
 *  - 心跳闹钟（每 5 分钟）——保证被系统杀掉进程后还能自己醒来
 *  - 系统网络变化广播（CONNECTIVITY_CHANGE / WIFI_STATE_CHANGE）——连上 WiFi 时尽快响应
 *
 * 每次都先判定"在不在校园网"：
 *  - 在  → 拉起守护服务（静默，不亮通知）
 *  - 不在 → 停掉守护和网速服务，什么都不留
 */
class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (!prefs.autoEnabled) {
            LoginService.stop(context)
            return
        }

        // 广播里做网络探测必须异步，否则会卡住主线程
        val pending = goAsync()
        Thread {
            try {
                if (CampusNet.isCampus(context, prefs)) {
                    LoginService.startQuiet(context)
                    if (prefs.speedEnabled) runCatching { SpeedService.start(context) }
                } else {
                    LoginService.pause(context)
                    SpeedService.stop(context)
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

    /** 5 分钟一次：不在校园网时这一步只是"看一眼 WiFi"，几乎不耗电 */
    private const val INTERVAL_MS = 5 * 60 * 1000L

    private fun pending(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx,
            REQUEST_CODE,
            Intent(ctx, GuardReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        runCatching {
            am.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + INTERVAL_MS,
                INTERVAL_MS,
                pending(ctx)
            )
        }
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(pending(ctx)) }
    }
}
