// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

// The two-user interop scenario against a live TossiCore MCX (IdMS + client SIP access over TLS):
//   gradle :core:interop --args="<idmsBaseUrl> <sipHost> <sipPort> <caPemPath> <credsFile> <groupUri>"
// credsFile: two lines "username password". Prints PASS/FAIL per step and never a credential or a token; identities
// are masked. Exit code 0 only when every step passed.
package org.tossi.mcx.core.interop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.tossi.mcx.core.McxException
import org.tossi.mcx.core.ClientConfig
import org.tossi.mcx.core.DataFile
import org.tossi.mcx.core.VideoSink
import org.tossi.mcx.core.VideoSource
import org.tossi.mcx.core.media.Nal
import org.tossi.mcx.core.media.VideoFrame
import org.tossi.mcx.core.DataStatus
import org.tossi.mcx.core.FloorState
import org.tossi.mcx.core.Urgency
import org.tossi.mcx.core.CallKind
import org.tossi.mcx.core.Ids
import org.tossi.mcx.core.McxClient
import org.tossi.mcx.core.McxLog
import org.tossi.mcx.core.Pkce
import org.tossi.mcx.core.Registration
import org.tossi.mcx.core.jvm.JvmTlsConnector
import org.tossi.mcx.core.jvm.JvmUdpFactory
import org.tossi.mcx.core.jvm.NullOutput
import org.tossi.mcx.core.jvm.SilenceInput
import org.tossi.mcx.core.jvm.ToneInput
import org.tossi.mcx.core.jvm.pinnedTlsContext
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import kotlin.system.exitProcess

const val CLIENT_ID = "tossi-mcx-android"
const val REDIRECT_URI = "org.tossi.mcx:/oauth2redirect"
const val SCOPE = "openid 3gpp:mcptt:ptt_server 3gpp:mc:data_service"

class Session(val token: String, val mcpttId: String)

/** OIDC authorization code + PKCE (S256) the way the app does it: post the login form, keep the 302, swap the code. */
class IdmsLogin(private val base: String, private val tls: SSLContext) {
    fun login(username: String, password: String): Session {
        val verifier = Pkce.verifier()
        val state = Ids.hex(16)
        val auth = post(
            "$base/authorize",
            mapOf(
                "response_type" to "code", "client_id" to CLIENT_ID, "redirect_uri" to REDIRECT_URI, "scope" to SCOPE,
                "state" to state, "code_challenge" to Pkce.challenge(verifier), "code_challenge_method" to "S256",
                "username" to username, "password" to password,
            ),
        )
        check(auth.first == 302) { "authorize answered HTTP ${auth.first}, want 302" }
        val location = auth.third ?: error("authorize gave no Location")
        check(location.startsWith("$REDIRECT_URI?")) { "authorize redirected elsewhere" }
        val q = location.substringAfter('?').split('&').associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        check(q["state"] == state) { "state did not come back" }
        val code = q["code"] ?: error("no code in the redirect")
        val tok = post(
            "$base/token",
            mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to REDIRECT_URI, "client_id" to CLIENT_ID,
                "code_verifier" to verifier),
        )
        check(tok.first == 200) { "token answered HTTP ${tok.first}" }
        val json = tok.second
        val access = json("access_token", json) ?: error("no access_token")
        check(json("token_type", json).equals("Bearer", ignoreCase = true)) { "token_type is not Bearer" }
        val claims = String(Base64.getUrlDecoder().decode(access.split('.')[1]), Charsets.UTF_8)
        val mcpttId = json("mcptt_id", claims) ?: error("no mcptt_id claim")
        return Session(access, mcpttId)
    }

    private fun json(name: String, s: String): String? =
        Regex("\"" + Regex.escape(name) + "\"\\s*:\\s*\"([^\"]*)\"").find(s)?.groupValues?.get(1)

    /** POSTs a form over the pinned TLS; returns (status, body, Location). Redirects are not followed. */
    private fun post(url: String, form: Map<String, String>): Triple<Int, String, String?> {
        val c = URI(url).toURL().openConnection() as HttpsURLConnection
        try {
            c.sslSocketFactory = tls.socketFactory // the default hostname check stays: the IP SAN must match
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.setRequestProperty("Accept", "application/json")
            val body = form.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }
            c.outputStream.use { it.write(body.toByteArray()) }
            val status = c.responseCode
            val text = (if (status < 400) c.inputStream else c.errorStream)?.use { String(it.readBytes()) } ?: ""
            return Triple(status, text, c.getHeaderField("Location"))
        } finally {
            c.disconnect()
        }
    }
}

private var failures = 0

/** A camera stand-in: 15 frames a second, a keyframe (SPS, PPS, IDR) first and whenever one is asked for. */
class SyntheticVideo : VideoSource {
    @Volatile private var keyNext = true
    @Volatile var keyframesAsked = 0
    @Volatile var sent = 0
    private var t = 0L
    val firstIdr: ByteArray = ByteArray(6000) { if (it == 0) 0x65 else (it * 7 + 3).toByte() }

    override fun start() {}
    override fun requestKeyframe() {
        keyframesAsked++
        keyNext = true
    }
    override fun read(timeoutMs: Long): VideoFrame? {
        Thread.sleep(66)
        t += 66_000
        sent++
        if (keyNext) {
            keyNext = false
            return VideoFrame(listOf(byteArrayOf(0x67, 0x42, 0, 0x1f), byteArrayOf(0x68, 0x01), firstIdr), t, true)
        }
        return VideoFrame(listOf(ByteArray(1800) { if (it == 0) 0x41 else (it + sent).toByte() }), t, false)
    }
    override fun stop() {}
}

/** A screen stand-in: keeps what it is given. */
class CollectingVideo : VideoSink {
    val frames = java.util.concurrent.CopyOnWriteArrayList<VideoFrame>()
    override fun start() {}
    override fun write(frame: VideoFrame) {
        frames += frame
    }
    override fun stop() {}
}

private fun step(name: String, ok: Boolean, detail: String = "") {
    if (!ok) failures++
    println((if (ok) "PASS " else "FAIL ") + name + if (detail.isNotEmpty()) " ($detail)" else "")
}

/** Runs block; an exception is the step's FAIL, with its class and message (which never carry secrets). */
private suspend fun <T> attempt(name: String, block: suspend () -> T): T? = try {
    block().also { step(name, true) }
} catch (e: Exception) {
    step(name, false, e.javaClass.simpleName + ": " + Ids.clean(e.message ?: "", 120))
    null
}

fun main(args: Array<String>) {
    if (args.size != 6) {
        System.err.println("usage: interop <idmsBaseUrl> <sipHost> <sipPort> <caPemPath> <credsFile> <groupUri>")
        exitProcess(2)
    }
    val (idms, sipHost, sipPortText, caPath, credsPath) = args.toList()
    val group = args[5]
    val caPem = File(caPath).readText()
    val creds = File(credsPath).readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { it.split(Regex("\\s+"), limit = 2) }
    if (creds.size < 2 || creds.any { it.size != 2 }) {
        System.err.println("interop: the creds file needs two lines \"username password\"")
        exitProcess(2)
    }
    val code = runBlocking { scenario(idms.trimEnd('/'), sipHost, sipPortText.toInt(), caPem, creds, group) }
    println(if (code == 0) "INTEROP PASS" else "INTEROP FAIL ($failures failed)")
    exitProcess(code)
}

private suspend fun scenario(idms: String, sipHost: String, sipPort: Int, caPem: String, creds: List<List<String>>, group: String): Int {
    val domain = group.substringAfter('@')
    val cfg = ClientConfig(sipHost, sipPort, domain, "sip:mcptt@$domain", "TossiCore-MCX-Interop/0.1")
    val login = IdmsLogin(idms, pinnedTlsContext(caPem))
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val tone = ToneInput()
    val out2 = NullOutput()
    fun logger(who: String) = McxLog { level, msg -> println("  [$who] $level $msg") }
    val cam1 = SyntheticVideo()
    val screen2 = CollectingVideo()
    val c1 = McxClient(cfg, JvmTlsConnector(caPem), JvmUdpFactory(), tone, NullOutput(), scope, log = logger("user1"),
        videoIn = cam1, videoOut = CollectingVideo())
    val c2 = McxClient(cfg, JvmTlsConnector(caPem), JvmUdpFactory(), SilenceInput(), out2, scope, log = logger("user2"),
        videoIn = SyntheticVideo(), videoOut = screen2)
    try {
        val s1 = attempt("login user1 (IdMS code + PKCE)") { login.login(creds[0][0], creds[0][1]) }
        val s2 = attempt("login user2 (IdMS code + PKCE)") { login.login(creds[1][0], creds[1][1]) }
        if (s1 == null || s2 == null) return 1
        println("  user1 is ${Ids.mask(s1.mcpttId)}, user2 is ${Ids.mask(s2.mcpttId)}")

        // Phase C: the group list from the server (GMS), with the token; a forged token gets 401
        val gmsUrl = idms.substringBefore("/idms") + "/gms/groups"
        val (gmsCode, gmsBody) = httpsGet(gmsUrl, s1.token, caPem)
        step("user1 gets its groups from the GMS", gmsCode == 200 && gmsBody.contains(group) &&
            gmsBody.contains(s2.mcpttId), "HTTP $gmsCode")
        step("a forged token gets no group list", httpsGet(gmsUrl, "forged.token.x", caPem).first == 401)

        attempt("register user1") { c1.register(s1.token, s1.mcpttId) } ?: return 1
        attempt("register user2") { c2.register(s2.token, s2.mcpttId) } ?: return 1
        step("both registered", c1.state.value.registration == Registration.Registered && c2.state.value.registration == Registration.Registered)

        attempt("join $group user1") { c1.joinGroup(group) } ?: return 1
        attempt("join $group user2") { c2.joinGroup(group) } ?: return 1
        delay(300) // the NAT latch probes reach the server

        c1.pushToTalk(true)
        val granted = withTimeoutOrNull(5_000) { c1.state.first { it.call?.floor == FloorState.HasPermission } } != null
        step("user1 floor request -> HasPermission", granted, c1.state.value.call?.floor?.name ?: "no call")
        val seen = withTimeoutOrNull(3_000) { c2.state.first { it.call?.talker == s1.mcpttId } } != null
        step("user2 sees talker = user1", seen, "talker " + Ids.mask(c2.state.value.call?.talker))

        val sentOk = withTimeoutOrNull(5_000) {
            while (c1.mediaStats().rtpSent < 50) delay(10)
            true
        } == true
        c1.pushToTalk(false)
        step("user1 sends 50 RTP frames", sentOk, "sent ${c1.mediaStats().rtpSent}")
        delay(500) // the last packets and the playout delay
        val got = c2.mediaStats()
        step("user2 receives >= 40 RTP frames", got.rtpReceived >= 40, "received ${got.rtpReceived}, played ${out2.loud.get()} loud frames")

        val released = withTimeoutOrNull(3_000) { c1.state.first { it.call?.floor == FloorState.NoPermission } } != null
        step("user1 floor release -> NoPermission", released, c1.state.value.call?.floor?.name ?: "no call")
        val idle = withTimeoutOrNull(3_000) { c2.state.first { it.call?.talker == null } } != null
        step("user2 sees the floor idle", idle)

        attempt("leave user1") { c1.leaveGroup() }
        attempt("leave user2") { c2.leaveGroup() }
        step("both out of the call", c1.state.value.call == null && c2.state.value.call == null)

        // Phase B: a pre-arranged emergency group call. user2 is invited and comes in by itself; user1, holding PTT
        // as a real press would, keeps the floor its INVITE asked for (implicit request), and talks.
        c1.pushToTalk(true)
        attempt("user1 starts an emergency group call") { c1.startGroupCall(group, urgency = Urgency.Emergency) }
        val inCall = withTimeoutOrNull(5_000) { c2.state.first { it.call != null } }?.call
        step("user2 is invited and answers by itself", inCall?.kind == CallKind.Prearranged, inCall?.kind?.name ?: "no call")
        step("user2 sees an emergency call from user1", inCall?.urgency == Urgency.Emergency && inCall.caller == s1.mcpttId,
            "urgency ${inCall?.urgency}, caller ${Ids.mask(inCall?.caller)}")
        val implicit = withTimeoutOrNull(5_000) { c1.state.first { it.call?.floor == FloorState.HasPermission } } != null
        step("user1 holds the floor from its INVITE", implicit, c1.state.value.call?.floor?.name ?: "no call")
        val sentBefore = c1.mediaStats().rtpSent
        val recvBefore = c2.mediaStats().rtpReceived
        val sent2 = withTimeoutOrNull(5_000) {
            while (c1.mediaStats().rtpSent < sentBefore + 25) delay(10)
            true
        } == true
        c1.pushToTalk(false)
        delay(500)
        val recv2 = c2.mediaStats().rtpReceived - recvBefore
        step("user2 hears the emergency talker (>= 15 frames)", sent2 && recv2 >= 15, "received $recv2")
        attempt("user1 leaves the emergency call") { c1.leaveGroup() }
        attempt("user2 leaves the emergency call") { c2.leaveGroup() }

        // an emergency alert and its cancel, from user1 to the group
        attempt("user1 raises an emergency alert") { c1.sendEmergencyAlert(group) }
        val alerted = withTimeoutOrNull(3_000) { c2.state.first { it.alerts.firstOrNull()?.active == true } }
        step("user2 gets the alert, from user1", alerted?.alerts?.first()?.from == s1.mcpttId,
            "from ${Ids.mask(alerted?.alerts?.first()?.from)}")
        attempt("user1 cancels the alert") { c1.sendEmergencyAlert(group, raise = false) }
        val cancelled = withTimeoutOrNull(3_000) { c2.state.first { it.alerts.firstOrNull()?.active == false } } != null
        step("user2 sees the cancel", cancelled)

        // Phase C: affiliation. user2 listens to no group: user1's group call does not ring it; then it listens again
        c2.setAffiliation(emptyList())
        delay(500) // the PUBLISH is answered
        attempt("user1 calls the group (user2 muted)") { c1.startGroupCall(group) }
        val rang = withTimeoutOrNull(2_000) { c2.state.first { it.call != null } } != null
        step("user2, not listening, is not invited", !rang)
        attempt("user1 ends that call") { c1.leaveGroup() }
        delay(300)
        c2.setAffiliation(listOf(group))
        delay(500)
        attempt("user1 calls the group again") { c1.startGroupCall(group) }
        val rangNow = withTimeoutOrNull(5_000) { c2.state.first { it.call != null } } != null
        step("user2, listening again, is invited", rangNow)
        attempt("user1 leaves") { c1.leaveGroup() }
        attempt("user2 leaves") { c2.leaveGroup() }

        // Radio mode (2026-11-12): late entry. user2 is offline while user1 starts a call, signs in during it and is
        // rung in by itself; a hang-up is respected; a switch joins only a call that runs; leaving for another reason
        // than a hang-up gets the call offered again.
        attempt("user2 unregisters") { c2.unregister() }
        delay(300)
        attempt("user1 calls the group (user2 offline)") { c1.startGroupCall(group) }
        attempt("user2 registers again during the call") { c2.register(s2.token, s2.mcpttId) }
        val late = withTimeoutOrNull(5_000) { c2.state.first { it.call?.groupUri == group } } != null
        step("user2, signing in during the call, is rung in by itself (late entry)", late)
        attempt("user2 hangs up") { c2.leaveGroup() }
        val back = withTimeoutOrNull(2_500) { c2.state.first { it.call != null } } != null
        step("user2 hung up: not rung into that call again", !back)
        attempt("user2 switches back into the running call") { c2.switchTo(group) }
        step("user2 is in the running call again, asking for no floor",
            c2.state.value.call?.groupUri == group && c2.state.value.call?.floor == FloorState.NoPermission,
            c2.state.value.call?.floor?.name ?: "no call")
        attempt("user2 leaves, not as a hang-up") { c2.leaveGroup(byUser = false) }
        val again = withTimeoutOrNull(5_000) { c2.state.first { it.call?.groupUri == group } } != null
        step("user2, free again, is rung into the running call", again)
        attempt("user1 leaves") { c1.leaveGroup() }
        attempt("user2 leaves") { c2.leaveGroup() }
        delay(300)
        val ended = runCatching { c2.switchTo(group) }.exceptionOrNull() as? McxException
        step("a switch to a call that ended starts nothing (404)", ended?.code == 404 && c2.state.value.call == null,
            "code ${ended?.code}, call ${c2.state.value.call?.groupUri ?: "none"}")

        // Phase F: MCData. A group text and its delivery notice; a one-to-one text and its read notice; a file
        // through the content server, downloaded by its recipient only, and its download notice.
        val text = "on scene, two casualties"
        val sent = attempt("user1 texts the group") { c1.sendText(group, true, text) }
        val gotText = withTimeoutOrNull(5_000) { c2.state.first { s -> s.messages.any { it.id == sent?.id } } }
            ?.messages?.firstOrNull { it.id == sent?.id }
        step("user2 gets it, from user1, in the group", gotText?.text == text && gotText.from == s1.mcpttId && gotText.thread == group,
            "from ${Ids.mask(gotText?.from)}")
        step("user1 hears it was delivered", withTimeoutOrNull(5_000) {
            c1.state.first { s -> s.messages.any { it.id == sent?.id && it.status == DataStatus.Delivered } }
        } != null)
        val direct = attempt("user2 texts user1") { c2.sendText(s1.mcpttId, false, "copy that") }
        val inbox1 = withTimeoutOrNull(5_000) { c1.state.first { s -> s.messages.any { it.id == direct?.id } } }
        step("user1 gets it", inbox1 != null)
        direct?.let { c1.markRead(it.id) }
        step("user2 hears it was read", withTimeoutOrNull(5_000) {
            c2.state.first { s -> s.messages.any { it.id == direct?.id && it.status == DataStatus.Read } }
        } != null)

        val filesUrl = idms.substringBefore("/idms") + "/mcdata/files"
        val octets = ByteArray(300_000) { (it * 31 + 7).toByte() } // several TCP segments, under the 1200 MSS
        val (upCode, upBody) = httpsPost(filesUrl, s1.token, caPem, octets, "application/octet-stream", "scene.bin")
        val fileUrl = Regex("\"url\":\"([^\"]+)\"").find(upBody)?.groupValues?.get(1)
        step("user1 uploads a file", upCode == 201 && fileUrl != null, "HTTP $upCode")
        if (fileUrl != null) {
            val (early, _) = httpsGetBytes(fileUrl, s2.token, caPem)
            step("user2 cannot download it before it is sent to them", early == 404, "HTTP $early")
            attempt("user1 sends the file to user2") {
                c1.sendFile(s2.mcpttId, false, DataFile(fileUrl, "scene.bin", "application/octet-stream", octets.size.toLong()))
            }
            val fm = withTimeoutOrNull(5_000) { c2.state.first { s -> s.messages.any { it.file?.url == fileUrl } } }
                ?.messages?.firstOrNull { it.file?.url == fileUrl }
            step("user2 gets the file message", fm?.file?.name == "scene.bin" && fm.file.size == octets.size.toLong())
            val (dlCode, dl) = httpsGetBytes(fileUrl, s2.token, caPem)
            step("user2 downloads the same octets", dlCode == 200 && dl.contentEquals(octets), "HTTP $dlCode, ${dl.size} octets")
            fm?.let { c2.fileDownloaded(it.id) }
            step("user1 hears it was downloaded", withTimeoutOrNull(5_000) {
                c1.state.first { s -> s.messages.any { it.file?.url == fileUrl && it.status == DataStatus.Downloaded } }
            } != null)
        }

        // MCVideo: both join the group's video call; user1 transmits; user2 sees its frames, the same octets; a member
        // joining mid-stream gets a keyframe (the server asks the transmitter for one); user1 stops: the call is idle.
        attempt("user1 joins the video call") { c1.joinVideo(group) }
        attempt("user2 joins the video call") { c2.joinVideo(group) }
        c1.transmitVideo(true)
        val sending = withTimeoutOrNull(5_000) { c1.state.first { it.video?.transmission == FloorState.HasPermission } } != null
        step("user1 may transmit (Transmission Granted)", sending, c1.state.value.video?.transmission?.name ?: "no video call")
        val videoSeen = withTimeoutOrNull(5_000) { c2.state.first { it.video?.transmitter == s1.mcpttId } } != null
        step("user2 sees user1 transmitting", videoSeen)
        delay(2_000)
        val frames = screen2.frames.toList()
        val firstKey = frames.firstOrNull()
        step("user2 shows user1's video (>= 15 frames, from a keyframe)",
            frames.size >= 15 && firstKey?.keyframe == true, "${frames.size} frames, sent ${cam1.sent}")
        step("the keyframe arrives as sent (SPS, PPS, a 6000-octet IDR in fragments)",
            firstKey != null && firstKey.nals.size == 3 && firstKey.nals[2].contentEquals(cam1.firstIdr))
        val askedBefore = cam1.keyframesAsked
        attempt("user2 leaves the video call") { c2.leaveVideo() }
        val before = screen2.frames.size
        attempt("user2 joins it again") { c2.joinVideo(group) }
        delay(1_500)
        step("joining mid-stream asks the transmitter for a keyframe", cam1.keyframesAsked > askedBefore,
            "asked ${cam1.keyframesAsked - askedBefore} more")
        step("user2 shows video again, from a keyframe", screen2.frames.size > before &&
            screen2.frames[before].keyframe)
        c1.transmitVideo(false)
        val videoIdle = withTimeoutOrNull(5_000) { c2.state.first { it.video?.transmitter == null && it.video != null } } != null
        step("user1 stops: user2 sees nobody transmitting", videoIdle)
        attempt("user1 leaves the video call") { c1.leaveVideo() }
        attempt("user2 leaves the video call") { c2.leaveVideo() }
        step("no SRTP packet refused", c1.mediaStats().srtpRejected == 0L && c2.mediaStats().srtpRejected == 0L,
            "user1 ${c1.mediaStats().srtpRejected}, user2 ${c2.mediaStats().srtpRejected}")

        attempt("unregister user1") { c1.unregister() }
        attempt("unregister user2") { c2.unregister() }
        step("both unregistered", c1.state.value.registration == Registration.Unregistered &&
            c2.state.value.registration == Registration.Unregistered)
    } finally {
        c1.close()
        c2.close()
        scope.cancel()
    }
    return if (failures == 0) 0 else 1
}

/** POST body to url (an upload to the content server) with the Bearer token: the status and the answer. */
private fun httpsPost(url: String, token: String, caPem: String, body: ByteArray, type: String, name: String): Pair<Int, String> {
    val conn = java.net.URL(url).openConnection() as javax.net.ssl.HttpsURLConnection
    conn.sslSocketFactory = pinnedTlsContext(caPem).socketFactory
    conn.requestMethod = "POST"
    conn.doOutput = true
    conn.setFixedLengthStreamingMode(body.size)
    conn.setRequestProperty("Authorization", "Bearer $token")
    conn.setRequestProperty("Content-Type", type)
    conn.setRequestProperty("X-File-Name", URLEncoder.encode(name, "UTF-8"))
    conn.connectTimeout = 5_000
    conn.readTimeout = 30_000
    return try {
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        code to ((if (code in 200..299) conn.inputStream else conn.errorStream)?.use { String(it.readNBytes(64 * 1024)) } ?: "")
    } finally {
        conn.disconnect()
    }
}

/** GET url with the Bearer token: the status and the octets (up to 1 MiB). */
private fun httpsGetBytes(url: String, token: String, caPem: String): Pair<Int, ByteArray> {
    val conn = java.net.URL(url).openConnection() as javax.net.ssl.HttpsURLConnection
    conn.sslSocketFactory = pinnedTlsContext(caPem).socketFactory
    conn.setRequestProperty("Authorization", "Bearer $token")
    conn.connectTimeout = 5_000
    conn.readTimeout = 30_000
    return try {
        val code = conn.responseCode
        code to ((if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readNBytes(1 shl 20) } ?: ByteArray(0))
    } finally {
        conn.disconnect()
    }
}

/** GET url with the Bearer token over TLS pinned to caPem: the status and the body (a few KB at most). */
private fun httpsGet(url: String, token: String, caPem: String): Pair<Int, String> {
    val conn = java.net.URL(url).openConnection() as javax.net.ssl.HttpsURLConnection
    conn.sslSocketFactory = pinnedTlsContext(caPem).socketFactory
    conn.setRequestProperty("Authorization", "Bearer $token")
    conn.connectTimeout = 5_000
    conn.readTimeout = 5_000
    return try {
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { String(it.readNBytes(64 * 1024)) } ?: ""
        code to body
    } finally {
        conn.disconnect()
    }
}
