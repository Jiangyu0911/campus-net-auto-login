package com.gjq.campuslogin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机 / 应用更新后被拉起：先挂心跳闹钟，再判断是否在校园网。
 * 不在校园网就什么都不启动 —— 满足"没连校园网不需要这个服务"。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (!prefs.autoEnabled) return

        GuardAlarm.schedule(context)
        LogStore.add(context, "开机自启：检查是否在校园网")

        val pending = goAsync()
        Thread {
            try {
                if (CampusNet.isCampus(context, prefs)) {
                    LogStore.add(context, "在校园网，拉起守护")
                    LoginService.startQuiet(context)
                    if (prefs.speedEnabled) runCatching { SpeedService.start(context) }
                } else {
                    LogStore.add(context, "不在校园网，不启动")
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { pending.finish() }
            }
        }.start()
    }
}
