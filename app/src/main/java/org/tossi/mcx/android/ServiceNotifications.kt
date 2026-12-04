// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import org.tossi.mcx.MainActivity
import org.tossi.mcx.R
import org.tossi.mcx.core.FloorState
import org.tossi.mcx.core.Registration

/** The service's ongoing notification: one line of state (masked identity only), tap opens the app. */
class ServiceNotifications(private val service: Service, private val groupName: (String) -> String) {
    private val manager = service.getSystemService(NotificationManager::class.java)
    private val lock = Any()
    private var lastText: String? = null

    @Volatile var posting = false // only while the service is in the foreground

    init {
        manager.createNotificationChannel(
            NotificationChannel(MESSAGE_CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Short messages and files from your groups and contacts"
            },
        )
        // emergencies: the alarm sound and a strong vibration, over Do Not Disturb where the user allowed it, on the
        // lock screen (a channel's sound and vibration are fixed once made: a new id for new settings)
        manager.createNotificationChannel(
            NotificationChannel(EMERGENCY_CHANNEL, "Emergencies", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Emergency alerts and emergency calls of your groups: full screen, alarm sound, vibration"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 400, 800, 400, 800)
                setSound(
                    android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM),
                    android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                )
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setBypassDnd(true)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(SESSION_CHANNEL, "Sign-in reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Asks you to sign in again before your TOSSI Core MCX session ends"
            },
        )
        val channel = NotificationChannel(
            CHANNEL,
            service.getString(R.string.notification_channel_call),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = service.getString(R.string.notification_channel_call_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun build(state: McxUiState): Notification {
        val open = PendingIntent.getActivity(
            service, 0,
            Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val offline = PendingIntent.getService(
            service, 1,
            Intent(service, McxService::class.java).setAction(McxService.ACTION_OFFLINE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(service, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mcx)
            .setContentTitle(service.getString(R.string.app_name))
            .setContentText(text(state))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            // in a call it shows on the lock screen, with its Talk button: PTT without unlocking or opening the app
            // (the text is the group and a masked talker only)
            .setVisibility(if (state.call != null) Notification.VISIBILITY_PUBLIC else Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
        state.call?.let { call ->
            val talking = call.floor == FloorState.HasPermission || call.floor == FloorState.PendingRequest ||
                call.floor == FloorState.Queued
            val ptt = PendingIntent.getService(
                service, 4,
                Intent(service, McxService::class.java).setAction(McxService.ACTION_PTT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(service, R.drawable.ic_stat_mcx),
                    if (talking) "Stop talking" else "Talk",
                    ptt,
                ).build(),
            )
        }
        builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(service, R.drawable.ic_stat_mcx),
                    "Go offline",
                    offline,
                ).build(),
            )
        if (state.call != null) {
            val leave = PendingIntent.getService(
                service, 3,
                Intent(service, McxService::class.java).setAction(McxService.ACTION_LEAVE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(service, R.drawable.ic_stat_mcx),
                    service.getString(R.string.action_leave),
                    leave,
                ).build(),
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    /** The session ends at [endsAt]: ask for a new sign-in (it keeps the registration and the call). */
    fun renewReminder(endsAt: Long) {
        val open = PendingIntent.getActivity(
            service, 2,
            Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val minutes = ((endsAt - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)
        val n = Notification.Builder(service, SESSION_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mcx)
            .setContentTitle("Sign in again")
            .setContentText("Your TOSSI Core MCX session ends in about $minutes min. Sign in to stay connected.")
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        manager.notify(RENEW_ID, n)
    }

    fun cancelRenewReminder() {
        manager.cancel(RENEW_ID)
    }

    /**
     * An emergency (alert or call): the emergency screen over everything, lock screen included (a full-screen intent),
     * with the alarm sound repeating until the user acts (FLAG_INSISTENT). Where Android does not allow full-screen
     * intents (Android 14, not granted), it is a heads-up notification that still sounds and vibrates.
     */
    fun emergency(title: String, text: String) {
        val screen = PendingIntent.getActivity(
            service, 5,
            Intent(service, org.tossi.mcx.EmergencyActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(org.tossi.mcx.EmergencyActivity.EXTRA_TITLE, title)
                .putExtra(org.tossi.mcx.EmergencyActivity.EXTRA_TEXT, text), // the group and a masked caller only
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(service, EMERGENCY_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mcx)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            .setColor(0xFFB71C1C.toInt())
            .build()
        n.flags = n.flags or Notification.FLAG_INSISTENT
        manager.notify(EMERGENCY_ID, n)
    }

    /** The emergency is over (ended by its raiser): the alarm stops. */
    fun cancelEmergency() {
        manager.cancel(EMERGENCY_ID)
    }

    /** Whether Android lets this app show the emergency screen over the lock screen (Android 14 asks the user). */
    fun canShowFullScreen(): Boolean = Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent()

    /**
     * A new message. Its text shows on an unlocked phone only: the lock screen says that one came, not what it says
     * or who sent it (VISIBILITY_PRIVATE with a public version).
     */
    fun message(title: String, text: String) {
        val open = PendingIntent.getActivity(
            service, 6,
            Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val public = Notification.Builder(service, MESSAGE_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mcx)
            .setContentTitle("New MCX message")
            .build()
        val n = Notification.Builder(service, MESSAGE_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mcx)
            .setContentTitle(title)
            .setContentText(text.take(200))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        manager.notify(MESSAGE_ID, n)
    }

    fun cancelMessages() {
        manager.cancel(MESSAGE_ID)
    }

    /** Re-posts only when the line changes (state flows emit on every floor change). */
    fun update(state: McxUiState) {
        if (!posting) return
        val text = text(state)
        synchronized(lock) {
            if (text == lastText) return
            lastText = text
        }
        manager.notify(ID, build(state))
    }

    private fun text(state: McxUiState): String {
        val call = state.call
        return when {
            call != null -> groupName(call.groupUri) + ": " + when (call.floor) {
                FloorState.HasPermission -> "you are talking"
                FloorState.PendingRequest -> "requesting the floor"
                FloorState.Queued -> "queued for the floor"
                FloorState.PendingRelease -> "releasing the floor"
                FloorState.NoPermission -> if (call.talker != null) "listening" else "idle"
            }
            state.registration == Registration.Registered -> service.getString(R.string.notification_registered)
            state.registration == Registration.Registering -> "Connecting"
            else -> state.status ?: "Not registered"
        }
    }

    companion object {
        const val ID = 1001
        private const val RENEW_ID = 1002
        const val EMERGENCY_ID = 1003
        private const val EMERGENCY_CHANNEL = "mcx-emergency"
        private const val MESSAGE_ID = 1004
        private const val MESSAGE_CHANNEL = "mcx-messages"
        private const val CHANNEL = "mcx-call"
        private const val SESSION_CHANNEL = "mcx-session"
    }
}
