package com.gjq.campuslogin

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 校园网"到场"触发器。收到信号只做一件事：派一个 Job 去干活。
 *
 * 用 JobScheduler 而不是前台服务，所以**全程不会有任何常驻通知**。
 * 真正的判断（有没有连 WiFi、在不在校园网）都在 [LoginOnce] 里，
 * 那里会顺手把心跳间隔调成合适的值。
 */
class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (!prefs.autoEnabled) {
            LoginJob.cancel(context)
            GuardAlarm.cancel(context)
            LoginOnce.clearWarn(context)
            return
        }
        LoginJob.schedule(context)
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
