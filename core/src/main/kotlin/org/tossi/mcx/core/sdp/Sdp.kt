// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.sdp

import org.tossi.mcx.core.media.SrtpKey

/** The client's SDP offer (RFC 8866, RFC 3264) for an MCPTT call, as internal/session/sdp.go reads it. */
data class SdpOffer(
    val ip: String,
    val rtpPort: Int, // RTCP is on rtpPort + 1 (RFC 3550 §11): the server's relay expects it there
    val floorPort: Int,
    val sessionId: Long,
    val queueing: Boolean = true,
    val mediaKey: SrtpKey? = null, // the key of the voice this client sends (SRTP, SDES RFC 4568); null: in the clear
    val floorKey: SrtpKey? = null, // the key of the floor control it sends (SRTCP)
    /**
     * An MCVideo offer: H.264 video (TS 26.281: Constrained Baseline, packetization mode 1) with keyframe requests
     * (rtcp-fb pli), and an "MCVideo" transmission control line (TS 24.581 §12.1.2) in place of "MCPTT".
     */
    val video: Boolean = false,
) {
    init {
        require(rtpPort in 1..65534 && floorPort in 1..65535) { "SDP ports" }
        require((mediaKey == null) == (floorKey == null)) { "SRTP for both streams or neither" }
        require(ip.isNotEmpty() && ip.all { it.isLetterOrDigit() || it == '.' || it == ':' }) { "SDP address" }
    }

    fun encode(): String {
        val ipv = if (ip.contains(':')) "IP6" else "IP4"
        val sb = StringBuilder(256)
        fun line(s: String) = sb.append(s).append("\r\n")
        line("v=0")
        line("o=- $sessionId $sessionId IN $ipv $ip")
        line("s=-")
        line("c=IN $ipv $ip")
        line("t=0 0")
        val profile = if (mediaKey != null) "RTP/SAVP" else "RTP/AVP"
        if (video) {
            line("m=video $rtpPort $profile ${Sdp.H264_PT}")
            line("a=rtpmap:${Sdp.H264_PT} H264/90000")
            line("a=fmtp:${Sdp.H264_PT} profile-level-id=42e01f;packetization-mode=1")
            line("a=rtcp-fb:${Sdp.H264_PT} nack pli")
        } else {
            line("m=audio $rtpPort $profile 0")
            line("a=rtpmap:0 PCMU/8000")
            line("a=ptime:20")
        }
        line("a=sendrecv")
        mediaKey?.let { line("a=crypto:" + it.sdes(Sdp.CRYPTO_TAG)) }
        val control = if (video) "MCVideo" else "MCPTT"
        line("m=application $floorPort udp $control")
        if (queueing) line("a=fmtp:$control mc_queueing") // TS 24.380 §14.2: this client's requests may wait in the queue
        floorKey?.let { line("a=crypto:" + it.sdes(Sdp.CRYPTO_TAG)) }
        return sb.toString()
    }
}

/**
 * What the client takes from the server's SDP answer: where to send voice and floor control, and the server's SRTP
 * keys for what it sends (null when the answer has none: the client then refuses the call).
 */
data class SdpAnswer(
    val ip: String,
    val rtpPort: Int,
    val payloadType: Int,
    val codec: String,
    val floorPort: Int,
    val queueing: Boolean,
    val mediaKey: SrtpKey? = null,
    val floorKey: SrtpKey? = null,
    val video: Boolean = false, // an MCVideo answer: H.264 on the media line, transmission control
)

class SdpException(message: String) : Exception(message)

object Sdp {
    /** The tag of this client's a=crypto lines: the answer's key must carry it (RFC 4568 §7.1.2). */
    const val CRYPTO_TAG = 1
    /** The RTP payload type of this client's H.264 (dynamic, RFC 3551 §6). */
    const val H264_PT = 96
    private val RTP_PROFILES = setOf("RTP/AVP", "RTP/SAVP", "RTP/AVPF", "RTP/SAVPF")

    private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")
    private val IPV6 = Regex("""^[0-9A-Fa-f:.]{2,45}$""")

    /** Reads an answer: the first accepted audio line and the first accepted MCPTT floor line; c= by media or session. */
    fun parseAnswer(text: String): SdpAnswer {
        var sessionIp: String? = null
        var audioIp: String? = null
        var rtpPort = -1
        var pt = -1
        var codec: String? = null
        var floorPort = -1
        var queueing = false
        var mediaKey: SrtpKey? = null
        var floorKey: SrtpKey? = null
        var video = false
        var section = 0 // 0 session, 1 audio, 2 floor, 3 other
        for (raw in text.split('\n')) {
            val line = raw.trimEnd('\r')
            if (line.length < 2 || line[1] != '=') continue
            val v = line.substring(2)
            when (line[0]) {
                'c' -> {
                    val f = v.trim().split(Regex("\\s+"))
                    if (f.size != 3 || f[0] != "IN" || (f[1] != "IP4" && f[1] != "IP6")) throw SdpException("c= line not read")
                    val ip = f[2].substringBefore('/')
                    if (section == 0) sessionIp = ip else if (section == 1) audioIp = ip
                }
                'm' -> {
                    val f = v.trim().split(Regex("\\s+"))
                    if (f.size < 4) throw SdpException("m= line not read")
                    val port = f[1].substringBefore('/').toIntOrNull()?.takeIf { it in 0..65535 }
                        ?: throw SdpException("m= port not read")
                    section = when {
                        (f[0] == "audio" || f[0] == "video") && f[2] in RTP_PROFILES && rtpPort < 0 && port != 0 -> {
                            rtpPort = port
                            video = f[0] == "video"
                            pt = f[3].toIntOrNull()?.takeIf { it in 0..127 } ?: throw SdpException("audio format not read")
                            1
                        }
                        f[0] == "application" && f[2].equals("udp", true) && f[3] == (if (video) "MCVideo" else "MCPTT") &&
                            floorPort < 0 && port != 0 -> {
                            floorPort = port
                            2
                        }
                        else -> 3
                    }
                }
                'a' -> {
                    val name = v.substringBefore(':')
                    val value = v.substringAfter(':', "")
                    if (section == 1 && name == "rtpmap" && value.substringBefore(' ').toIntOrNull() == pt) {
                        codec = value.substringAfter(' ').trim()
                    }
                    if (section == 2 && name == "fmtp" && (value.startsWith("MCPTT") || value.startsWith("MCVideo"))) {
                        queueing = value.substringAfter(' ', "").split(';').any { it.trim() == "mc_queueing" }
                    }
                    if ((section == 1 || section == 2) && name == "crypto") { // the first usable one with our tag
                        SrtpKey.parseSdes(value)?.takeIf { it.first == CRYPTO_TAG }?.let { (_, k) ->
                            if (section == 1 && mediaKey == null) mediaKey = k
                            if (section == 2 && floorKey == null) floorKey = k
                        }
                    }
                }
            }
        }
        if (rtpPort <= 0) throw SdpException("the answer accepts no audio")
        if (floorPort <= 0) throw SdpException("the answer accepts no floor control")
        val ip = audioIp ?: sessionIp ?: throw SdpException("the answer gives no address")
        if (ip == "0.0.0.0" || ip == "::") throw SdpException("the answer gives no address")
        // an IP literal only: a name would make the media sockets resolve a server-chosen host (a DNS lookup on the
        // client's actor thread, and a target picked by DNS rather than by the authenticated server)
        if (!IPV4.matches(ip) && !(ip.contains(':') && IPV6.matches(ip))) throw SdpException("the answer's address is not an IP address")
        if (video) {
            val name = codec ?: throw SdpException("the answer names no video codec")
            if (!name.equals("H264/90000", ignoreCase = true)) throw SdpException("the answer's video codec is not H.264")
            return SdpAnswer(ip, rtpPort, pt, name, floorPort, queueing, mediaKey, floorKey, video = true)
        }
        val name = codec ?: if (pt == 0) "PCMU/8000" else null
        if (name == null || !name.equals("PCMU/8000", ignoreCase = true)) throw SdpException("the answer's codec is not PCMU/8000")
        return SdpAnswer(ip, rtpPort, pt, name, floorPort, queueing, mediaKey, floorKey)
    }
}
