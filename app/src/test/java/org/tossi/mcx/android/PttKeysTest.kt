// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.media.AudioDeviceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PttKeysTest {
    private val ptt = 286 // a rugged phone's PTT key code
    private val hold = PttKeyConfig(keyCodes = setOf(ptt), mode = PttMode.Hold)

    @Test
    fun holdToTalk() {
        assertEquals(PttAct.Press, PttRules.onKey(hold, ptt, down = true, repeatCount = 0))
        assertNull(PttRules.onKey(hold, ptt, down = true, repeatCount = 3), "the key's auto-repeat is not a new press")
        assertEquals(PttAct.Release, PttRules.onKey(hold, ptt, down = false, repeatCount = 0))
        assertNull(PttRules.onKey(hold, 25, down = true, repeatCount = 0), "a key not taught is the system's (volume down)")
    }

    @Test
    fun pressToStartPressToStop() {
        val toggle = hold.copy(mode = PttMode.Toggle)
        assertEquals(PttAct.Toggle, PttRules.onKey(toggle, ptt, true, 0))
        assertNull(PttRules.onKey(toggle, ptt, false, 0), "the release does nothing")
    }

    @Test
    fun aHeadsetButtonToggles() {
        assertEquals(PttAct.Toggle, PttRules.onMediaButton(PttKeyConfig(), 79, true, 0)) // HEADSETHOOK
        assertEquals(PttAct.Toggle, PttRules.onMediaButton(PttKeyConfig(), 85, true, 0)) // PLAY_PAUSE
        assertNull(PttRules.onMediaButton(PttKeyConfig(), 79, false, 0))
        assertNull(PttRules.onMediaButton(PttKeyConfig(mediaButton = false), 79, true, 0), "switched off")
        assertNull(PttRules.onMediaButton(PttKeyConfig(), 87, true, 0), "next track is not PTT")
    }

    @Test
    fun backHomeAndPowerCannotBeTaught() {
        for (k in listOf(3, 4, 26, 187)) assertFalse(PttRules.teachable(k), "key $k")
        assertTrue(PttRules.teachable(ptt))
        assertTrue(PttRules.teachable(24), "volume up may be a phone's PTT")
    }

    @Test
    fun theVoiceGoesToTheHeadsetWhenThereIsOne() {
        val speaker = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        assertEquals(speaker, AudioRouting.pickRoute(listOf(speaker, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)))
        assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioRouting.pickRoute(listOf(speaker, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
        assertEquals(AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioRouting.pickRoute(listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, speaker)))
        assertEquals(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioRouting.pickRoute(listOf(speaker, AudioDeviceInfo.TYPE_WIRED_HEADSET)))
        assertNull(AudioRouting.pickRoute(emptyList()))
    }
}
