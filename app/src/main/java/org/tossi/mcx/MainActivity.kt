// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import org.tossi.mcx.ui.McxApp
import org.tossi.mcx.ui.McxViewModel
import org.tossi.mcx.ui.TossiMcxTheme

/** The only activity: hosts the Compose UI and asks for the runtime permissions (microphone, notifications). */
class MainActivity : ComponentActivity() {
    private val vm: McxViewModel by viewModels()

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.onPermissions(micGranted())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        org.tossi.mcx.android.CrashLog.install(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TossiMcxTheme {
                McxApp(vm, onGoOnline = this@MainActivity::goOnline, onAllowBackground = this@MainActivity::allowBackground,
                    onAllowFullScreen = this@MainActivity::allowFullScreen)
            }
        }
        if (savedInstanceState == null) askPermissions()
        if (savedInstanceState == null) setupLink(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setupLink(intent)
    }

    /** org.tossi.mcx.setup:... from the NMS's QR code: shown to confirm on the setup screen, never applied by itself. */
    private fun setupLink(intent: android.content.Intent?) {
        val uri = intent?.data ?: return
        if (intent.action == android.content.Intent.ACTION_VIEW && uri.scheme == org.tossi.mcx.android.SetupCode.SCHEME) {
            vm.onSetupLink(uri.toString())
        }
    }

    /** A taught PTT key (a rugged phone's PTT key, a BLE button) while the app is on screen. */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN || event.action == android.view.KeyEvent.ACTION_UP) {
            if (vm.onKey(event.keyCode, event.action == android.view.KeyEvent.ACTION_DOWN, event.repeatCount)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        vm.onPermissions(micGranted()) // the user may have changed them in Settings
    }

    /** Asks Android to let the app run in the background (battery optimisation off), else opens its settings list. */
    private fun allowBackground() {
        val ask = android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(android.net.Uri.parse("package:$packageName"))
        try {
            startActivity(ask)
        } catch (e: android.content.ActivityNotFoundException) {
            runCatching { startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    /** Android 14: the user allows the emergency screen to take the whole screen (its settings page for this app). */
    private fun allowFullScreen() {
        if (Build.VERSION.SDK_INT < 34) return
        runCatching {
            startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
                .setData(android.net.Uri.parse("package:$packageName")))
        }
    }

    private fun goOnline() {
        vm.goOnline() // without the microphone it waits for the grant, then starts
        if (!micGranted()) askPermissions()
    }

    private fun askPermissions() {
        val missing = wanted().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            vm.onPermissions(true)
        } else {
            permissionRequest.launch(missing.toTypedArray())
        }
    }

    private fun wanted(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun micGranted(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
