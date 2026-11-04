package com.gjq.campuslogin

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LogStore {

    private const val MAX_LINES = 250
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    private fun file(ctx: Context) = File(ctx.filesDir, "campus.log")

    @Synchronized
    fun add(ctx: Context, msg: String) {
        val f = file(ctx)
        runCatching {
            f.appendText("${fmt.format(Date())}  $msg\n")
            val lines = f.readLines()
            if (lines.size > MAX_LINES) {
                f.writeText(lines.takeLast(MAX_LINES - 50).joinToString("\n") + "\n")
            }
        }
    }

    fun read(ctx: Context): String =
        runCatching { file(ctx).readText() }.getOrDefault("")

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }
}
