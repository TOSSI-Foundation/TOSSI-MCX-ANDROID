// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.sip

/**
 * The parts of an <mcpttinfo> document (TS 24.379 Annex F.1) the client reads, in the server's INVITE (which call it
 * is invited to) and MESSAGE (an emergency alert). Elements are found by local name, whatever their namespace prefix.
 * Only what is there is believed: the server has already put the caller's identity from their token.
 */
data class McpttInfo(
    val sessionType: String?,
    val requestUri: String?, // the group, or for a private call this client's own ID
    val callingUser: String?,
    val emergency: Boolean,
    val imminentPeril: Boolean,
    val broadcast: Boolean,
    val alert: Boolean?, // true: an alert raised, false: cancelled, null: not an alert
    val video: Boolean = false, // an <mcvideoinfo>: an MCVideo call (TS 24.281)
) {
    companion object {
        private const val MAX_LEN = 16 * 1024
        private val ROOT = Regex("<(?:\\w+:)?mcpttinfo[\\s>]")
        private val VIDEO_ROOT = Regex("<(?:\\w+:)?mcvideoinfo[\\s>]")

        /** Reads an <mcpttinfo> document; null when it is none (or too large to be one). */
        fun parse(xml: String?): McpttInfo? {
            if (xml == null || xml.length > MAX_LEN) return null
            val video = VIDEO_ROOT.containsMatchIn(xml)
            if (!video && !ROOT.containsMatchIn(xml)) return null
            val svc = if (video) "mcvideo" else "mcptt"
            fun text(name: String): String? =
                Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>([^<]*)</(?:\\w+:)?$name>").find(xml)?.groupValues?.get(1)
                    ?.let(::unescape)?.trim()
            fun uri(name: String): String? =
                Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>\\s*<(?:\\w+:)?${svc}URI>([^<]*)</(?:\\w+:)?${svc}URI>").find(xml)
                    ?.groupValues?.get(1)?.let(::unescape)?.trim()
            fun flag(name: String): Boolean? = when (text(name)?.lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
            return McpttInfo(
                sessionType = text("session-type"),
                requestUri = uri("$svc-request-uri"),
                callingUser = uri("$svc-calling-user-id"),
                emergency = flag("emergency-ind") == true,
                imminentPeril = flag("imminentperil-ind") == true,
                broadcast = flag("broadcast-ind") == true,
                alert = flag("alert-ind"),
                video = video,
            )
        }

        private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&")
    }
}
