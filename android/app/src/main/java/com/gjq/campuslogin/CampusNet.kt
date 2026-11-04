package com.gjq.campuslogin

import android.content.Context

/**
 * 校园网"在不在场"的判断。
 *
 * 判断依据不用 SSID（Android 10+ 读 SSID 要定位权限），而是：
 *   1. 当前是否连着 WiFi（没有任何权限要求）
 *   2. 门户地址 10.10.31.5 是否真的回包
 * 出了校园网，这个私有地址必然不可达 —— 这就是最可靠的"到场"信号。
 */
object CampusNet {

    fun isOnWifi(ctx: Context): Boolean = PortalClient.onWifi(ctx)

    /** 连着 WiFi 并且门户可达 = 在校园网里 */
    fun isCampus(ctx: Context, p: Prefs = Prefs(ctx)): Boolean =
        isOnWifi(ctx) && PortalClient.portalReachable(ctx, p)
}
