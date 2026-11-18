// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.util.Log
import org.tossi.mcx.core.McxLog

/**
 * The app's only log sink. Lines are plain ASCII, subscriber identities go through [UserIds.mask] before they get here,
 * and callers pass events and exception class names only: never tokens, passwords, codes, SDP keys or message text.
 */
object AppLog {
    private const val TAG = "TossiMcx"
    private const val MAX = 200

    fun info(event: String, detail: String = "") {
        Log.i(TAG, line(event, detail))
    }

    fun warn(event: String, detail: String = "") {
        Log.w(TAG, line(event, detail))
    }

    /** Logs a failure by its exception class only: messages can quote server text or addresses. */
    fun failure(event: String, error: Throwable) {
        Log.w(TAG, line(event, error.javaClass.simpleName))
    }

    /** The engine's own lines (already masked by :core): DEBUG is dropped, the rest keep their level. */
    fun engine(level: McxLog.Level, message: String) {
        val text = line("core", message)
        when (level) {
            McxLog.Level.DEBUG -> Unit
            McxLog.Level.INFO -> Log.i(TAG, text)
            McxLog.Level.WARN -> Log.w(TAG, text)
            McxLog.Level.ERROR -> Log.e(TAG, text)
        }
    }

    private fun line(event: String, detail: String): String {
        val text = if (detail.isEmpty()) event else "$event $detail"
        val out = StringBuilder(minOf(text.length, MAX))
        for (ch in text) {
            if (out.length >= MAX) break
            out.append(if (ch in ' '..'~') ch else '?')
        }
        return out.toString()
    }
}

/** Subscriber identity helpers: masking for logs and screens, and comparing two MCPTT IDs by their user part. */
object UserIds {
    /** "sip:001010100007489@ims.example.org" -> "***7489"; short or empty ids are fully hidden. */
    fun mask(id: String?): String {
        if (id.isNullOrBlank()) return "-"
        val user = userPart(id)
        return if (user.length <= 4) "***" else "***" + user.takeLast(4)
    }

    /** The user part of a SIP/tel URI, without scheme, host and parameters. */
    fun userPart(id: String): String {
        val bare = id.trim().removePrefix("<").substringBefore('>')
        return bare.substringAfter(':', bare).substringBefore('@').substringBefore(';')
    }

    fun sameUser(a: String?, b: String?): Boolean =
        !a.isNullOrBlank() && !b.isNullOrBlank() && userPart(a).equals(userPart(b), ignoreCase = true)
}
