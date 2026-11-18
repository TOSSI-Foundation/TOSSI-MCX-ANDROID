// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Back online by itself after the phone restarts or the app is updated, when the user was online before (they did
 * not choose Go offline or Sign out): a radio switched on is on. Started from the background, the service takes no
 * microphone until the app is opened (Android's rule); it receives calls, alerts and messages meanwhile.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!McxService.wantsOnline(context)) return
        try {
            context.startForegroundService(Intent(context, McxService::class.java).setAction(McxService.ACTION_START))
            AppLog.info("back online by itself", "after=${if (intent.action == Intent.ACTION_BOOT_COMPLETED) "boot" else "update"}")
        } catch (e: Exception) {
            AppLog.failure("not started after boot", e)
        }
    }
}
