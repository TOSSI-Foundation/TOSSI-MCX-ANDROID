// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.content.Context

/** How a PTT button acts: held down to talk (the radio way), or pressed once to start and once to stop. */
enum class PttMode { Hold, Toggle }

/**
 * This phone's PTT buttons (kept on the phone: the buttons are the device's, not the user's):
 *  - keyCodes: keys taught on the PTT button screen (a rugged phone's PTT key, a BLE button that types a key). They
 *    reach the app while it is on screen.
 *  - mediaButton: a Bluetooth headset's or speaker-mic's button, through a media session, also in the background. It
 *    gives a press only (no release one can trust), so it always toggles.
 */
data class PttKeyConfig(
    val keyCodes: Set<Int> = emptySet(),
    val mode: PttMode = PttMode.Hold,
    val mediaButton: Boolean = true,
)

/** What a button event asks for. */
enum class PttAct { Press, Release, Toggle }

/**
 * The button rules, without Android (tested in PttKeysTest): a taught key in Hold mode presses on its first down
 * (the key's auto-repeat while held is not a new press) and releases on up; in Toggle mode its first down toggles.
 * Keys that are not taught are not the app's: null, and the system handles them.
 */
object PttRules {
    fun onKey(cfg: PttKeyConfig, keyCode: Int, down: Boolean, repeatCount: Int): PttAct? {
        if (keyCode !in cfg.keyCodes) return null
        return when (cfg.mode) {
            PttMode.Hold -> when {
                down && repeatCount == 0 -> PttAct.Press
                down -> null // held: the floor is already asked for
                else -> PttAct.Release
            }
            PttMode.Toggle -> if (down && repeatCount == 0) PttAct.Toggle else null
        }
    }

    /** A media button (headset): its first down toggles; everything else is swallowed while PTT owns the button. */
    fun onMediaButton(cfg: PttKeyConfig, keyCode: Int, down: Boolean, repeatCount: Int): PttAct? {
        if (!cfg.mediaButton || keyCode !in MEDIA_KEYS) return null
        return if (down && repeatCount == 0) PttAct.Toggle else null
    }

    /** Keys a user may not teach: they keep their meaning (back, home, power, the app switcher). */
    fun teachable(keyCode: Int): Boolean = keyCode !in RESERVED && keyCode > 0

    // KEYCODE_HEADSETHOOK 79, MEDIA_PLAY_PAUSE 85, MEDIA_PLAY 126, MEDIA_PAUSE 127
    private val MEDIA_KEYS = setOf(79, 85, 126, 127)

    // KEYCODE_HOME 3, BACK 4, POWER 26, MENU 82, APP_SWITCH 187
    private val RESERVED = setOf(3, 4, 26, 82, 187)
}

/** Reads and writes [PttKeyConfig] (app-private preferences). */
internal class PttKeyStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("tossi-mcx-ptt-keys", Context.MODE_PRIVATE)

    fun load(): PttKeyConfig = PttKeyConfig(
        keyCodes = prefs.getStringSet("keys", emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }.toSet(),
        mode = runCatching { PttMode.valueOf(prefs.getString("mode", PttMode.Hold.name)!!) }.getOrDefault(PttMode.Hold),
        mediaButton = prefs.getBoolean("media", true),
    )

    fun save(cfg: PttKeyConfig) {
        prefs.edit()
            .putStringSet("keys", cfg.keyCodes.map { it.toString() }.toSet())
            .putString("mode", cfg.mode.name)
            .putBoolean("media", cfg.mediaButton)
            .apply()
    }
}
