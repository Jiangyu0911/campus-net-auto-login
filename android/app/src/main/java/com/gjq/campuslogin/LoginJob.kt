package com.gjq.campuslogin

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * 后台执行入口。
 *
 * 为什么用 JobScheduler 而不是前台服务：前台服务必须在通知栏挂一条常驻通知，
 * 这是 Android 的硬性规定 —— 那正是"明明关了通知还显示"的根源。
 * JobScheduler 不需要任何通知，跑完就退，系统还能保证它被执行。
 *
 * 触发时机：开机、连上 WiFi、桌面小组件按钮、兜底心跳、App 内手动操作。
 */
class LoginJob : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            runCatching { LoginOnce.run(this) }
            runCatching { jobFinished(params, false) }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 3001

        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, LoginJob::class.java))
                .setOverrideDeadline(0L)
                .build()
            runCatching { js.schedule(info) }
        }

        fun cancel(ctx: Context) {
            runCatching { ctx.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
        }
    }
}
