// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.sip

/** The MCPTT ICSI an MCPTT INVITE asks for (TS 24.379 §6.2.1), written as cmd/mcx-client writes it. */
const val MCPTT_ACCEPT_CONTACT = "*;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mcptt\""

/** The MIME type of the MCPTT info part (TS 24.379 §F.1). */
const val MCPTT_INFO_TYPE = "application/vnd.3gpp.mcptt-info+xml"
const val MCVIDEO_INFO_TYPE = "application/vnd.3gpp.mcvideo-info+xml" // TS 24.281: <mcvideoinfo>

/** The boundary of the INVITE's multipart/mixed body, as cmd/mcx-client uses it. */
const val MULTIPART_BOUNDARY = "mcx"

/** A dialog's or a registration's fixed parts: who we are, the Call-ID, our tag, where we are reached. */
data class Leg(
    val ownUri: String, // our MCPTT ID (the token's mcptt_id)
    val callId: String,
    val fromTag: String,
    val viaHost: String, // the sent-by of our Via: our IP, or a .invalid name (RFC 7118 style)
    val contact: String, // our Contact URI: sip:<instance>@<host>;transport=tls;ob
    val userAgent: String,
)

/** Builds the requests the client sends over its TLS flow. Every value from the outside is checked for CR/LF. */
object Requests {
    private fun base(method: String, ruri: String, leg: Leg, to: String, cseq: Long, branch: String): MutableList<Header> =
        mutableListOf(
            Header("Via", "SIP/2.0/TLS ${safeHeaderValue(leg.viaHost)};branch=$branch;rport"),
            Header("Max-Forwards", "70"),
            Header("From", "<${safeHeaderValue(leg.ownUri)}>;tag=${leg.fromTag}"),
            Header("To", safeHeaderValue(to)),
            Header("Call-ID", leg.callId),
            Header("CSeq", "$cseq $method"),
        ).also { require(ruri.none { it == ' ' || it == '\r' || it == '\n' }) { "Request-URI" } }

    private fun bearer(token: String): Header {
        // a JWT is three base64url parts: nothing else may reach the header (no injection of CR/LF or spaces)
        require(token.isNotEmpty() && token.all { it.isLetterOrDigit() && it.code < 128 || it in "-_.~+/=" }) {
            "the access token is not a JWT"
        }
        return Header("Authorization", "Bearer $token")
    }

    /**
     * REGISTER (RFC 3261 §10.2) for an outbound flow (RFC 5626 §4.2: +sip.instance, reg-id), with the access token as a
     * Bearer credential (RFC 8898). expires 0 removes the binding.
     */
    fun register(registrar: String, leg: Leg, cseq: Long, branch: String, instance: String, expires: Int, token: String): SipRequest {
        val h = base("REGISTER", registrar, leg, "<${leg.ownUri}>", cseq, branch)
        h += Header("Contact", "<${leg.contact}>;+sip.instance=\"<urn:uuid:$instance>\";reg-id=1")
        h += Header("Expires", expires.toString())
        h += Header("Supported", "outbound, path")
        h += bearer(token)
        h += Header("User-Agent", safeHeaderValue(leg.userAgent))
        return SipRequest("REGISTER", registrar, h)
    }

    /** INVITE of a chat group call (TS 24.379 §10.1.2.2.1): the SDP offer and the MCPTT info in multipart/mixed. */
    fun invite(psi: String, leg: Leg, cseq: Long, branch: String, token: String, sdp: String, groupUri: String): SipRequest {
        val h = base("INVITE", psi, leg, "<$psi>", cseq, branch)
        h += Header("Contact", "<${leg.contact}>")
        h += Header("Accept-Contact", MCPTT_ACCEPT_CONTACT)
        h += bearer(token)
        h += Header("User-Agent", safeHeaderValue(leg.userAgent))
        h += Header("Content-Type", "multipart/mixed;boundary=$MULTIPART_BOUNDARY")
        val body = McpttBody.multipart(sdp, McpttBody.info(groupUri, leg.ownUri))
        return SipRequest("INVITE", psi, h, body.toByteArray(Charsets.UTF_8))
    }

    /**
     * INVITE that starts a call or joins one (TS 24.379 §10.1.1.2.1, §10.1.2.2.1, §11.1.1.2.1): the SDP offer and the
     * given <mcpttinfo> document in multipart/mixed.
     */
    fun inviteWith(psi: String, leg: Leg, cseq: Long, branch: String, token: String, sdp: String, info: String,
                   runningOnly: Boolean = false): SipRequest {
        val h = base("INVITE", psi, leg, "<$psi>", cseq, branch)
        h += Header("Contact", "<${leg.contact}>")
        h += Header("Accept-Contact", MCPTT_ACCEPT_CONTACT)
        if (runningOnly) h += Header("Tossi-Join", "running") // join the group's call running now; never start one
        h += bearer(token)
        h += Header("User-Agent", safeHeaderValue(leg.userAgent))
        h += Header("Content-Type", "multipart/mixed;boundary=$MULTIPART_BOUNDARY")
        val type = if (info.contains("<mcvideoinfo")) MCVIDEO_INFO_TYPE else MCPTT_INFO_TYPE
        return SipRequest("INVITE", psi, h, McpttBody.multipart(sdp, info, type).toByteArray(Charsets.UTF_8))
    }

    /**
     * PUBLISH of this client's affiliation (TS 24.379 §9.2.2.2): the complete list of groups it listens to, as a PIDF
     * document, for expires seconds (0 withdraws it).
     */
    fun publish(psi: String, leg: Leg, cseq: Long, branch: String, token: String, pidf: String, expires: Int): SipRequest {
        val h = base("PUBLISH", psi, leg, "<${leg.ownUri}>", cseq, branch)
        h += Header("Event", "presence")
        h += Header("Expires", expires.toString())
        h += bearer(token)
        h += Header("User-Agent", safeHeaderValue(leg.userAgent))
        h += Header("Content-Type", "application/pidf+xml")
        return SipRequest("PUBLISH", psi, h, pidf.toByteArray(Charsets.UTF_8))
    }

    /** MESSAGE to the MCPTT service carrying an <mcpttinfo> document: an emergency alert or its cancel (§12.1.1.1). */
    fun message(psi: String, leg: Leg, cseq: Long, branch: String, token: String, info: String): SipRequest {
        val h = base("MESSAGE", psi, leg, "<$psi>", cseq, branch)
        h += bearer(token)
        h += Header("User-Agent", safeHeaderValue(leg.userAgent))
        h += Header("Content-Type", MCPTT_INFO_TYPE)
        return SipRequest("MESSAGE", psi, h, info.toByteArray(Charsets.UTF_8))
    }

    /** MESSAGE to the MCData service: a multipart body of octets (the info, the signalling, the payload). */
    fun dataMessage(psi: String, leg: Leg, cseq: Long, branch: String, token: String, contentType: String, body: ByteArray): SipRequest {
        val h = base("MESSAGE", psi, leg, "<$psi>", cseq, branch)
        h += bearer(token)
        h += Header("User-Agent", safeHeaderValue(leg.userAgent))
        h += Header("Content-Type", contentType)
        return SipRequest("MESSAGE", psi, h, body)
    }

    /**
     * ACK. For a 2xx it is a new transaction of the dialog (fresh branch, the remote target as Request-URI); for a
     * non-2xx it belongs to the INVITE transaction (its branch, its Request-URI) (RFC 3261 §13.2.2.4, §17.1.1.3).
     */
    fun ack(ruri: String, leg: Leg, to: String, cseq: Long, branch: String): SipRequest =
        SipRequest("ACK", ruri, base("ACK", ruri, leg, to, cseq, branch))

    /**
     * BYE: leaves the group call (RFC 3261 §15.1.1). No token: the server ties the dialog to the flow it came on, and
     * an expired token must not keep a client in a call.
     */
    fun bye(ruri: String, leg: Leg, to: String, cseq: Long, branch: String, reason: String? = null): SipRequest {
        val h = base("BYE", ruri, leg, to, cseq, branch)
        h += Header("User-Agent", safeHeaderValue(leg.userAgent))
        // the user hung up themselves (RFC 3326 Reason): the server does not ring them into this call again
        if (reason != null) h += Header("Reason", "SIP;cause=200;text=\"" + safeHeaderValue(reason).replace("\"", "'") + "\"")
        return SipRequest("BYE", ruri, h)
    }
}

/** The MCPTT INVITE body parts. */
object McpttBody {
    /** The <mcpttinfo> document of a chat group call, as cmd/mcx-client writes it. */
    fun info(groupUri: String, callingUser: String): String = info("chat", groupUri, callingUser)

    /**
     * The <mcpttinfo> document of a call: its session type (chat, prearranged, private), its target (the group, or
     * the user of a private call), the caller, and the call's indicators.
     */
    fun info(
        sessionType: String,
        requestUri: String,
        callingUser: String,
        emergency: Boolean = false,
        imminentPeril: Boolean = false,
        broadcast: Boolean = false,
        video: Boolean = false, // an <mcvideoinfo> (TS 24.281): the same elements, mcvideo in place of mcptt
    ): String {
        val flags = StringBuilder()
        if (emergency) flags.append("<emergency-ind>true</emergency-ind>")
        if (imminentPeril) flags.append("<imminentperil-ind>true</imminentperil-ind>")
        if (broadcast) flags.append("<broadcast-ind>true</broadcast-ind>")
        val svc = if (video) "mcvideo" else "mcptt"
        val ns = if (video) "urn:3gpp:ns:mcvideoInfo:1.0" else "urn:3gpp:ns:mcpttInfo:1.0"
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<${svc}info xmlns=\"$ns\"><$svc-Params><session-type>${xml(sessionType)}</session-type>" +
            "<$svc-request-uri type=\"Normal\"><${svc}URI>${xml(requestUri)}</${svc}URI></$svc-request-uri>" +
            "<$svc-calling-user-id type=\"Normal\"><${svc}URI>${xml(callingUser)}</${svc}URI></$svc-calling-user-id>" +
            flags + "</$svc-Params></${svc}info>"
    }

    /** The <mcpttinfo> document of an emergency alert (raise) or its cancel, for a group (TS 24.379 §12.1.1.1). */
    fun alert(groupUri: String, callingUser: String, raise: Boolean): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<mcpttinfo xmlns=\"urn:3gpp:ns:mcpttInfo:1.0\"><mcptt-Params>" +
            "<mcptt-request-uri type=\"Normal\"><mcpttURI>${xml(groupUri)}</mcpttURI></mcptt-request-uri>" +
            "<mcptt-calling-user-id type=\"Normal\"><mcpttURI>${xml(callingUser)}</mcpttURI></mcptt-calling-user-id>" +
            (if (raise) "<emergency-ind>true</emergency-ind>" else "") +
            "<alert-ind>$raise</alert-ind></mcptt-Params></mcpttinfo>"

    /** The PIDF document of an affiliation: one <affiliation group="..." status="affiliated"/> per group. */
    fun affiliation(ownUri: String, groups: List<String>): String {
        val tuples = StringBuilder()
        for (g in groups) {
            tuples.append("<p:affiliation group=\"").append(xml(g)).append("\" status=\"affiliated\"/>")
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
            "<presence xmlns=\"urn:ietf:params:xml:ns:pidf\" entity=\"${xml(ownUri)}\"><tuple id=\"mcx\">" +
            "<status><basic>open</basic></status><p:mcpttPI10 xmlns:p=\"urn:3gpp:ns:mcpttPresInfo:1.0\">" + tuples +
            "</p:mcpttPI10></tuple></presence>"
    }

    fun multipart(sdp: String, info: String, infoType: String = MCPTT_INFO_TYPE): String =
        "--$MULTIPART_BOUNDARY\r\nContent-Type: application/sdp\r\n\r\n" + sdp +
            "\r\n--$MULTIPART_BOUNDARY\r\nContent-Type: $infoType\r\n\r\n" + info +
            "\r\n--$MULTIPART_BOUNDARY--\r\n"

    /** The SDP of a message: its body when application/sdp, its application/sdp part when multipart/mixed. */
    fun sdpOf(msg: SipMessage): String? = partOf(msg, "application/sdp")

    /** The <mcpttinfo> document of a message: its body, or its part of a multipart/mixed body. */
    fun infoOf(msg: SipMessage): String? = partOf(msg, MCPTT_INFO_TYPE) ?: partOf(msg, MCVIDEO_INFO_TYPE)

    private fun partOf(msg: SipMessage, wanted: String): String? {
        val ct = msg.header("Content-Type") ?: return null
        val type = ct.substringBefore(';').trim().lowercase()
        val text = String(msg.body, Charsets.UTF_8)
        if (type == wanted) return text
        if (type != "multipart/mixed") return null
        val boundary = SipMessage.param(";" + ct.substringAfter(';', ""), "boundary") ?: return null
        for (part in text.split("--$boundary")) {
            val p = part.removePrefix("\r\n")
            val headEnd = p.indexOf("\r\n\r\n").takeIf { it >= 0 } ?: continue
            val head = p.substring(0, headEnd).lowercase()
            if (head.lines().any { it.startsWith("content-type:") && it.substringAfter(':').trim().startsWith(wanted) }) {
                return p.substring(headEnd + 4).removeSuffix("\r\n")
            }
        }
        return null
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
}
