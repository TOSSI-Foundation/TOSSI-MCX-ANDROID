// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.content.Context
import java.io.File

/**
 * The last crash, kept on the phone so the next start can say why the app closed (in the field there is no adb to
 * read the system log). Only the error's class, a short message with long digit runs masked (an IMSI, an MCPTT ID),
 * and the app's own stack lines: never a token, a key or a message's text.
 */
object CrashLog {
    private const val FILE = "last-crash.txt"

    /** Records the next uncaught error before the system's own handler ends the process. Safe to call twice. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is Recorder) return
        Thread.setDefaultUncaughtExceptionHandler(Recorder(app, previous))
    }

    private class Recorder(val app: Context, val previous: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            runCatching { File(app.filesDir, FILE).writeText(describe(t.name, e)) }
            previous?.uncaughtException(t, e)
        }
    }

    /** The crash in a few lines: thread, error, its causes, the app's frames (else the top frames). */
    fun describe(thread: String, e: Throwable): String {
        val sb = StringBuilder("Thread $thread\n")
        var c: Throwable? = e
        var depth = 0
        while (c != null && depth < 3) {
            if (depth > 0) sb.append("caused by ")
            sb.append(c.javaClass.name).append(": ").append(mask(c.message ?: "")).append('\n')
            val ours = c.stackTrace.filter { it.className.startsWith("org.tossi") }
            (ours.ifEmpty { c.stackTrace.toList() }).take(6).forEach {
                sb.append("  at ").append(it.className.substringAfterLast('.')).append('.').append(it.methodName)
                    .append(':').append(it.lineNumber).append('\n')
            }
            c = c.cause
            depth++
        }
        return sb.toString().take(2_000)
    }

    private fun mask(s: String) = s.replace(Regex("\\d{6,}")) { "***" + it.value.takeLast(4) }.take(200)

    fun read(context: Context): String? = runCatching { File(context.filesDir, FILE).takeIf { it.exists() }?.readText() }.getOrNull()

    fun clear(context: Context) {
        runCatching { File(context.filesDir, FILE).delete() }
    }
}
