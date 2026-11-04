package com.gjq.campuslogin

import android.content.Context

class Prefs(ctx: Context) {

    private val sp = ctx.applicationContext.getSharedPreferences("campus_login", Context.MODE_PRIVATE)
    private fun ed() = sp.edit()

    // ---------------------------------------------------------------- 登录配置

    var account: String
        get() = sp.getString("account", "") ?: ""
        set(v) = ed().putString("account", v.trim()).apply()

    var password: String
        get() = sp.getString("password", "") ?: ""
        set(v) = ed().putString("password", v).apply()

    var suffix: String
        get() = sp.getString("suffix", "@unicom") ?: "@unicom"
        set(v) = ed().putString("suffix", v.trim()).apply()

    var portal: String
        get() = sp.getString("portal", "10.10.31.5") ?: "10.10.31.5"
        set(v) = ed().putString("portal", v.trim()).apply()

    var port: Int
        get() = sp.getInt("port", 801)
        set(v) = ed().putInt("port", v).apply()

    var manualMac: String
        get() = sp.getString("manualMac", "") ?: ""
        set(v) = ed().putString(
            "manualMac",
            v.trim().replace(":", "").replace("-", "").replace(" ", "").uppercase()
        ).apply()

    var autoEnabled: Boolean
        get() = sp.getBoolean("auto", false)
        set(v) = ed().putBoolean("auto", v).apply()

    var lastStatus: String
        get() = sp.getString("lastStatus", "尚未运行") ?: "尚未运行"
        set(v) = ed().putString("lastStatus", v).apply()

    // ---------------------------------------------------------------- 网速通知

    var speedEnabled: Boolean
        get() = sp.getBoolean("speedEnabled", false)
        set(v) = ed().putBoolean("speedEnabled", v).apply()

    /** 0 = 静默（不显示任何通知，只看小组件）；1 = 仅异常时提示；2 = 常驻状态图标 */
    var notifyMode: Int
        get() = sp.getInt("notifyMode", if (sp.getBoolean("stateIcon", true)) 2 else 1)
        set(v) = ed().putInt("notifyMode", v.coerceIn(0, 2)).apply()

    /** 是否需要显示通知 */
    val notifyOn: Boolean get() = notifyMode > 0

    /** 是否常驻显示（否则只有异常才提示） */
    val notifyAlways: Boolean get() = notifyMode == 2

    // ---------------------------------------------------------------- 桌面小组件

    /** 0=未知/停用 1=已连接 2=处理中 3=异常 */
    var widgetState: Int
        get() = sp.getInt("widgetState", 0)
        set(v) = ed().putInt("widgetState", v).apply()

    var widgetTitle: String
        get() = sp.getString("widgetTitle", "校园网") ?: "校园网"
        set(v) = ed().putString("widgetTitle", v).apply()

    var widgetDetail: String
        get() = sp.getString("widgetDetail", "点「连接」开始") ?: "点「连接」开始"
        set(v) = ed().putString("widgetDetail", v).apply()

    /** 实时网速那一行，没有就留空 */
    var widgetSpeed: String
        get() = sp.getString("widgetSpeed", "") ?: ""
        set(v) = ed().putString("widgetSpeed", v).apply()

    var widgetAt: Long
        get() = sp.getLong("widgetAt", 0L)
        set(v) = ed().putLong("widgetAt", v).apply()

    // ---------------------------------------------------------------- 流量统计

    /** 上次采样到的设备累计字节，用来算增量；重启后会被重置检测 */
    var lastRawRx: Long
        get() = sp.getLong("lastRawRx", 0L)
        set(v) = ed().putLong("lastRawRx", v).apply()

    var lastRawTx: Long
        get() = sp.getLong("lastRawTx", 0L)
        set(v) = ed().putLong("lastRawTx", v).apply()

    var dayKey: String
        get() = sp.getString("dayKey", "") ?: ""
        set(v) = ed().putString("dayKey", v).apply()

    var dayRx: Long
        get() = sp.getLong("dayRx", 0L)
        set(v) = ed().putLong("dayRx", v).apply()

    var dayTx: Long
        get() = sp.getLong("dayTx", 0L)
        set(v) = ed().putLong("dayTx", v).apply()

    var monthKey: String
        get() = sp.getString("monthKey", "") ?: ""
        set(v) = ed().putString("monthKey", v).apply()

    var monthRx: Long
        get() = sp.getLong("monthRx", 0L)
        set(v) = ed().putLong("monthRx", v).apply()

    var monthTx: Long
        get() = sp.getLong("monthTx", 0L)
        set(v) = ed().putLong("monthTx", v).apply()

    var totalRx: Long
        get() = sp.getLong("totalRx", 0L)
        set(v) = ed().putLong("totalRx", v).apply()

    var totalTx: Long
        get() = sp.getLong("totalTx", 0L)
        set(v) = ed().putLong("totalTx", v).apply()

    fun resetTraffic() {
        ed().putLong("dayRx", 0).putLong("dayTx", 0)
            .putLong("monthRx", 0).putLong("monthTx", 0)
            .putLong("totalRx", 0).putLong("totalTx", 0)
            .apply()
    }
}
