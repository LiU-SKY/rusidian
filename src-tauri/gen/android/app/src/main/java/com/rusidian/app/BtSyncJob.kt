package com.rusidian.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Syncs with the paired PC in the background: every 15 minutes (the
 * shortest period Android allows), and right away when the phone connects
 * to the PC over Bluetooth ([BtAclReceiver]). When the PC is out of reach
 * the connection simply fails within seconds and the job ends.
 */
class BtSyncJob : JobService() {
    companion object {
        private const val PERIODIC = 7301
        private const val NOW = 7302

        fun schedule(context: Context) {
            val info = JobInfo.Builder(PERIODIC, ComponentName(context, BtSyncJob::class.java))
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build()
            context.getSystemService(JobScheduler::class.java)?.schedule(info)
        }

        fun runSoon(context: Context) {
            val info = JobInfo.Builder(NOW, ComponentName(context, BtSyncJob::class.java))
                .setMinimumLatency(2_000)
                .setOverrideDeadline(30_000)
                .build()
            context.getSystemService(JobScheduler::class.java)?.schedule(info)
        }

        fun cancel(context: Context) {
            context.getSystemService(JobScheduler::class.java)?.apply {
                cancel(PERIODIC)
                cancel(NOW)
            }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        if (BtSync.pairedAddress(this) == null || !BtSync.autoSync(this)) return false
        Thread {
            try {
                BtSync.sync(applicationContext)
            } catch (_: Exception) {
                // Out of reach or refused: recorded by BtSync, tried again later.
            }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
