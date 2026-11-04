package com.gjq.campuslogin

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 桌面小组件：一眼看状态，一点就连。
 *
 * - 状态与文案由 [LoginOnce] / [SpeedService] 写入 [Prefs]，这里只负责渲染
 * - 点卡片空白处打开 App，点「连接」直接触发一次登录
 * - 不自己轮询（省电），所有刷新都由服务或心跳驱动
 */
class CampusWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_CONNECT = "com.gjq.campuslogin.WIDGET_CONNECT"

        /** 0=未知/停用 1=已连接 2=处理中 3=异常 */
        const val S_IDLE = 0
        const val S_OK = 1
        const val S_WORK = 2
        const val S_WARN = 3

        /** 写入状态并立刻刷新桌面上的所有实例 */
        fun push(ctx: Context, state: Int, title: String, detail: String) {
            val p = Prefs(ctx)
            p.widgetState = state
            p.widgetTitle = title
            p.widgetDetail = detail
            p.widgetAt = System.currentTimeMillis()
            render(ctx)
        }

        /** 只更新速度那一行，不改变状态 */
        fun pushSpeed(ctx: Context, speed: String) {
            val p = Prefs(ctx)
            if (p.widgetSpeed == speed) return
            p.widgetSpeed = speed
            render(ctx)
        }

        fun render(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, CampusWidget::class.java))
            if (ids == null || ids.isEmpty()) return
            val p = Prefs(ctx)
            val rv = RemoteViews(ctx.packageName, R.layout.widget_campus)

            val bg = when (p.widgetState) {
                S_OK -> R.drawable.widget_bg_ok
                S_WORK -> R.drawable.widget_bg_work
                S_WARN -> R.drawable.widget_bg_warn
                else -> R.drawable.widget_bg_idle
            }
            rv.setInt(R.id.widget_root, "setBackgroundResource", bg)
            rv.setTextViewText(R.id.widget_title, p.widgetTitle)

            // 只保留一行有用信息：有网速就显示网速，没有就把这行藏起来
            val sub = if (p.widgetState == S_OK && p.widgetSpeed.isNotEmpty()) {
                p.widgetSpeed
            } else {
                p.widgetDetail
            }
            if (sub.isEmpty()) {
                rv.setViewVisibility(R.id.widget_detail, android.view.View.GONE)
            } else {
                rv.setViewVisibility(R.id.widget_detail, android.view.View.VISIBLE)
                rv.setTextViewText(R.id.widget_detail, sub)
            }
            rv.setTextViewText(
                R.id.widget_btn,
                when (p.widgetState) {
                    S_WORK -> "连接中…"
                    S_OK -> "重新连接"
                    else -> "连接"
                }
            )

            rv.setOnClickPendingIntent(R.id.widget_root, openApp(ctx))
            rv.setOnClickPendingIntent(R.id.widget_btn, connect(ctx))
            mgr.updateAppWidget(ids, rv)
        }

        private fun openApp(ctx: Context): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                ctx, 100, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun connect(ctx: Context): PendingIntent {
            val i = Intent(ctx, CampusWidget::class.java).setAction(ACTION_CONNECT)
            return PendingIntent.getBroadcast(
                ctx, 101, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        render(ctx)
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION_CONNECT) {
            // 一点就连：打开自动登录并把账号保存下来，服务自己判断在不在校园网
            val p = Prefs(ctx)
            p.autoEnabled = true
            runCatching { LoginJob.schedule(ctx) }
                .onFailure { push(ctx, S_WARN, "启动失败", it.message ?: "") }
            push(ctx, S_WORK, "正在连接…", "正在检查校园网")
            return
        }
        super.onReceive(ctx, intent)
    }

    override fun onEnabled(ctx: Context) {
        render(ctx)
    }
}
