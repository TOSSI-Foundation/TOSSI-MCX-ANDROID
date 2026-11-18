// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Call audio for the whole time the user is in a group call: communication mode (so the platform's voice tuning,
 * AEC and routing apply), audio focus, and the best device for voice: a Bluetooth headset or speaker-mic when one is
 * connected (a PTT accessory carries the voice, not only the button), else a wired one, else the loudspeaker (PTT
 * handsets are used hands-free). A device that connects or goes during the call moves the voice at once.
 */
class AudioRouting(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val lock = Any()
    private var active = false
    private var focus: AudioFocusRequest? = null
    private var sco = false // the pre-Android-12 Bluetooth path is on
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = reroute()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = reroute()
    }

    fun enterCall() {
        synchronized(lock) {
            if (active) return
            active = true
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .build()
            audio.requestAudioFocus(request)
            focus = request
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            route()
            audio.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
        }
    }

    fun exitCall() {
        synchronized(lock) {
            if (!active) return
            active = false
            audio.unregisterAudioDeviceCallback(devices)
            clear()
            audio.mode = AudioManager.MODE_NORMAL
            focus?.let { audio.abandonAudioFocusRequest(it) }
            focus = null
        }
    }

    private fun reroute() {
        synchronized(lock) {
            if (active) route()
        }
    }

    private fun route() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val available = audio.availableCommunicationDevices
            val pick = pickRoute(available.map { it.type }) ?: return
            available.firstOrNull { it.type == pick }?.let { dev ->
                if (audio.communicationDevice?.id != dev.id) audio.setCommunicationDevice(dev)
                AppLog.info("call audio", "device=${routeName(pick)}")
            }
            return
        }
        // Android 11: the Bluetooth hands-free (SCO) link, when a headset offers it; else the loudspeaker
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        @Suppress("DEPRECATION")
        when (pickRoute(outputs)) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> if (!sco && audio.isBluetoothScoAvailableOffCall) {
                audio.isSpeakerphoneOn = false
                audio.startBluetoothSco()
                audio.isBluetoothScoOn = true
                sco = true
            }
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> {
                stopSco()
                audio.isSpeakerphoneOn = true
            }
            else -> {
                stopSco()
                audio.isSpeakerphoneOn = false
            }
        }
    }

    private fun clear() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audio.clearCommunicationDevice()
        } else {
            stopSco()
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = false
        }
    }

    @Suppress("DEPRECATION")
    private fun stopSco() {
        if (!sco) return
        sco = false
        audio.isBluetoothScoOn = false
        audio.stopBluetoothSco()
    }

    companion object {
        /**
         * The device for the call's voice among the device types available: a Bluetooth LE Audio headset, else a
         * classic Bluetooth hands-free one, else a wired or USB headset, else the loudspeaker; null when none is.
         */
        fun pickRoute(types: Collection<Int>): Int? = PREFERENCE.firstOrNull { it in types }

        private val PREFERENCE = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )

        private fun routeName(type: Int) = when (type) {
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth-le"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET -> "headset"
            else -> "speaker"
        }
    }
}
