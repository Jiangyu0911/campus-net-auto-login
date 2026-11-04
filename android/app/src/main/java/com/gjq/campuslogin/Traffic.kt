package com.gjq.campuslogin

import android.net.TrafficStats
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 流量统计。
 *
 * 以设备累计字节（TrafficStats.getTotalRxBytes）为基准，用"本次 - 上次"求增量，
 * 这样即使服务中途停过，重新启动后也能把空档期的流量补上（只要没重启手机）。
 * 有些 ROM 不支持全设备统计，会退回到"本应用自身"的口径。
 */
object Traffic {

    data class Snapshot(val rx: Long, val tx: Long) {
        val total: Long get() = rx + tx
    }

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val monthFmt = SimpleDateFormat("yyyy-MM", Locale.US)

    fun dayKey(): String = dayFmt.format(Date())
    fun monthKey(): String = monthFmt.format(Date())

    /** 只读当前累计值，不改统计 */
    fun currentRaw(): Snapshot {
        var rx = TrafficStats.getTotalRxBytes()
        var tx = TrafficStats.getTotalTxBytes()
        if (rx < 0 || tx < 0) {
            val uid = android.os.Process.myUid()
            rx = TrafficStats.getUidRxBytes(uid)
            tx = TrafficStats.getUidTxBytes(uid)
        }
        return Snapshot(rx.coerceAtLeast(0L), tx.coerceAtLeast(0L))
    }

    /**
     * 采样一次：把增量累加进今日/本月/累计，返回当前累计快照。
     * 日切、月切会自动清零；计数器回退（如重启）时本次增量记 0，不产生负值。
     */
    @Synchronized
    fun poll(p: Prefs): Snapshot {
        val cur = currentRaw()
        val lastRx = p.lastRawRx
        val lastTx = p.lastRawTx

        val dRx = if (lastRx > 0 && cur.rx >= lastRx) cur.rx - lastRx else 0L
        val dTx = if (lastTx > 0 && cur.tx >= lastTx) cur.tx - lastTx else 0L

        p.lastRawRx = cur.rx
        p.lastRawTx = cur.tx

        val day = dayKey()
        val month = monthKey()
        if (p.dayKey != day) {
            p.dayKey = day
            p.dayRx = 0
            p.dayTx = 0
        }
        if (p.monthKey != month) {
            p.monthKey = month
            p.monthRx = 0
            p.monthTx = 0
        }

        if (dRx > 0) {
            p.dayRx += dRx
            p.monthRx += dRx
            p.totalRx += dRx
        }
        if (dTx > 0) {
            p.dayTx += dTx
            p.monthTx += dTx
            p.totalTx += dTx
        }
        return cur
    }

    // ---------------------------------------------------------------- 格式化

    fun size(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun speed(bytesPerSec: Long): String = size(bytesPerSec) + "/s"
}
