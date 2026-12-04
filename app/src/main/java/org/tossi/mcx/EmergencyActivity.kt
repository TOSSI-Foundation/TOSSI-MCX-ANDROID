// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx

import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tossi.mcx.android.ServiceNotifications
import org.tossi.mcx.ui.TossiMcxTheme

/**
 * The emergency screen: an emergency alert or call raised by a group member takes the whole screen, over the lock
 * screen, turns the display on and vibrates until the user acts (Open MCX, or Silence), at most [VIBRATE_MS]. The
 * notification's alarm sound stops with it. It shows only the group and a masked identity (the notification's text).
 */
class EmergencyActivity : ComponentActivity() {
    private var vibrator: Vibrator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        show(intent)
        vibrate()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        show(intent) // a second emergency while this one is on screen: the newest is shown
        vibrate()
    }

    private fun show(intent: Intent) {
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "Emergency"
        val text = intent.getStringExtra(EXTRA_TEXT) ?: ""
        setContent {
            TossiMcxTheme {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xFFB71C1C))
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("EMERGENCY", color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Black)
                    Text(title, color = Color.White, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    Text(text, color = Color.White, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                    Button(
                        onClick = { acknowledge(open = true) },
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFFB71C1C)),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Open MCX", fontWeight = FontWeight.Bold, fontSize = 20.sp) }
                    OutlinedButton(
                        onClick = { acknowledge(open = false) },
                        border = BorderStroke(2.dp, Color.White),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Silence", color = Color.White, fontSize = 18.sp)
                    }
                }
            }
        }
    }

    /** Vibrates in an alarm pattern, again and again, until the user acts or VIBRATE_MS passes. */
    private fun vibrate() {
        val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Vibrator::class.java)
        } ?: return
        vibrator = v
        val pattern = longArrayOf(0, 800, 400, 800, 400, 800, 1200)
        runCatching { v.vibrate(VibrationEffect.createWaveform(pattern, 0)) }
        window.decorView.postDelayed({ runCatching { v.cancel() } }, VIBRATE_MS)
    }

    private fun acknowledge(open: Boolean) {
        runCatching { vibrator?.cancel() }
        getSystemService(NotificationManager::class.java)?.cancel(ServiceNotifications.EMERGENCY_ID) // its sound stops
        if (open) startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    override fun onDestroy() {
        runCatching { vibrator?.cancel() }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        private const val VIBRATE_MS = 60_000L
    }
}
