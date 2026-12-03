// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import java.util.Base64

/**
 * The setup code a site's NMS shows (TOSSI Core > MCX) as a QR code and as text: this site's provisioning (where
 * TossiCore MCX and its IdMS are, the one CA the app trusts; nothing secret), so one app works at every site.
 *
 *   TOSSIMCX1.<base64url of the provisioning JSON>                 (pasted)
 *   org.tossi.mcx.setup:v1?c=<base64url of the provisioning JSON>  (a QR code opened by the phone's camera)
 *
 * Only the decoding is here (plain Kotlin, tested on the JVM); Provisioning.parse checks the content, and the user
 * confirms the server before anything is kept (a link can come from any app or page).
 */
object SetupCode {
    const val SCHEME = "org.tossi.mcx.setup"
    const val PREFIX = "TOSSIMCX1."
    const val MAX_CHARS = 16 * 1024

    class Invalid(message: String) : IllegalArgumentException(message)

    /** The provisioning JSON of a setup code or link. */
    fun decode(text: String): String {
        val t = text.trim()
        if (t.isEmpty()) throw Invalid("Paste the setup code from your NMS (TOSSI Core, MCX).")
        if (t.length > MAX_CHARS) throw Invalid("This setup code is too long.")
        val body = when {
            t.startsWith("$SCHEME:") ->
                Regex("""[?&]c=([A-Za-z0-9_=-]+)""").find(t)?.groupValues?.get(1) ?: throw Invalid("This setup link has no code.")
            t.startsWith(PREFIX) -> t.removePrefix(PREFIX)
            else -> throw Invalid("This is not a TOSSI MCX setup code: it starts with $PREFIX")
        }.filterNot { it.isWhitespace() }.trimEnd('=')
        val bytes = try {
            Base64.getUrlDecoder().decode(body)
        } catch (e: IllegalArgumentException) {
            throw Invalid("This setup code is damaged: copy it again.")
        }
        val json = String(bytes, Charsets.UTF_8)
        if (!json.trimStart().startsWith("{")) throw Invalid("This setup code is damaged: copy it again.")
        return json
    }

    /** The setup code of a provisioning JSON (what the NMS makes; here for the tests). */
    fun encode(json: String): String = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
}
