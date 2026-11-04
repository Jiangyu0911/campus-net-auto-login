package com.gjq.campuslogin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (prefs.autoEnabled) {
            LogStore.add(context, "开机自启：启动守护服务")
            runCatching { LoginService.start(context) }
        }
        if (prefs.speedEnabled) {
            LogStore.add(context, "开机自启：启动网速通知")
            runCatching { SpeedService.start(context) }
        }
    }
}
