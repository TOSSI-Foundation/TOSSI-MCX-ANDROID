// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/** How long to wait before the next try to come back online: doubles from [MIN_MS] up to [MAX_MS]. */
object OnlineRetry {
    const val MIN_MS = 15_000L
    const val MAX_MS = 15 * 60_000L

    /** The wait before try number [attempt] (0 = the first): 15 s, 30 s, 1 min, 2 min ... at most 15 min. */
    fun delayMs(attempt: Int): Long = minOf(MIN_MS shl attempt.coerceIn(0, 10), MAX_MS)
}

/**
 * Back online when a network is there, with no tap (operator 2026-11-15: "cant it by default go online as soon as
 * network comes"). While the user is online by choice (not Go offline, not Sign out) and the service is not running
 * (Android stopped it, or the server refused and the service stopped), Android runs this job once a network is
 * available and it starts the service again: the same start as after a reboot (BootReceiver), receiving calls, alerts
 * and messages, the microphone taken when the app is opened.
 *
 * Two jobs: a quick RETRY after the service stopped by itself (15 s doubling to 15 min, reset by a registration, so a
 * server that keeps refusing is not hammered) and a WATCH every 15 minutes (Android stopped the process). Both are kept
 * across a reboot; Go offline and Sign out cancel them.
 */
class OnlineJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (!McxService.wantsOnline(this) || McxService.running) return false
        try {
            startForegroundService(Intent(this, McxService::class.java).setAction(McxService.ACTION_START))
            AppLog.info("back online by itself", "after=network")
        } catch (e: Exception) { // Android refused a start from the background (the app's battery use is restricted)
            AppLog.failure("not started when the network came", e)
            if (params.jobId == RETRY_ID) retrySoon(this)
        }
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        private const val RETRY_ID = 4711
        private const val WATCH_ID = 4712
        private const val PREFS = "tossi-mcx-online-job"
        private const val WATCH_MS = 15 * 60_000L

        private fun jobs(context: Context) = context.getSystemService(JobScheduler::class.java)

        private fun job(context: Context, id: Int) =
            JobInfo.Builder(id, ComponentName(context, OnlineJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)

        /** The service stopped by itself while the user is online by choice: try again when a network is there. */
        fun retrySoon(context: Context) {
            if (!McxService.wantsOnline(context)) return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val attempt = prefs.getInt("attempt", 0)
            prefs.edit().putInt("attempt", attempt + 1).apply()
            runCatching {
                jobs(context)?.schedule(job(context, RETRY_ID).setMinimumLatency(OnlineRetry.delayMs(attempt)).build())
            }.onFailure { AppLog.failure("online retry not scheduled", it) }
        }

        /** The user went online: watched from now on, every 15 minutes with a network (idempotent: same job id). */
        fun watch(context: Context) {
            runCatching { jobs(context)?.schedule(job(context, WATCH_ID).setPeriodic(WATCH_MS).build()) }
                .onFailure { AppLog.failure("online watch not scheduled", it) }
        }

        /** Registered: the next stop starts from the shortest wait again. */
        fun registered(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("attempt", 0).apply()
            runCatching { jobs(context)?.cancel(RETRY_ID) }
        }

        /** Go offline or Sign out: nothing brings the phone back online by itself. */
        fun cancelAll(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("attempt", 0).apply()
            runCatching { jobs(context)?.cancel(RETRY_ID); jobs(context)?.cancel(WATCH_ID) }
        }
    }
}
