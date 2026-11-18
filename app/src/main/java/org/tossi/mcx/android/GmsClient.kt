// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection

/** A group as the server lists it: its URI, its name, and its members' MCPTT IDs. */
data class LiveGroup(val uri: String, val name: String, val members: List<String>)

/**
 * The group list from TossiCore MCX (GET /gms/groups on the IdMS's HTTPS port, the access token as the Bearer): the
 * groups this user is a member of, with their members. Pinned TLS 1.3 to the provisioned host, like the sign-in.
 * A list that has not changed since [etag] comes back as null (304): nothing to do.
 */
class GmsClient(private val provisioning: Provisioning) {
    class Result(val groups: List<LiveGroup>, val etag: String?)

    private val verifier = HostnameVerifier { host, session ->
        host.equals(provisioning.idmsHost, ignoreCase = true) &&
            session.protocol == "TLSv1.3" &&
            HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)
    }

    suspend fun fetch(session: Session, etag: String?): Result? = withContext(Dispatchers.IO) {
        val conn = URL(provisioning.gmsBaseUrl + "/groups").openConnection() as HttpsURLConnection
        conn.sslSocketFactory = provisioning.sslContext.socketFactory
        conn.hostnameVerifier = verifier
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Authorization", "Bearer " + session.accessToken)
        conn.setRequestProperty("Accept", "application/json")
        etag?.let { conn.setRequestProperty("If-None-Match", it) }
        try {
            when (val code = conn.responseCode) {
                304 -> null
                200 -> {
                    val text = conn.inputStream.use { s ->
                        val b = s.readNBytes(MAX_BODY + 1)
                        if (b.size > MAX_BODY) throw IOException("group list too large")
                        String(b, Charsets.UTF_8)
                    }
                    Result(parse(text), conn.getHeaderField("ETag"))
                }
                else -> throw IOException("group list: HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(text: String): List<LiveGroup> {
        val arr = JSONObject(text).optJSONArray("groups") ?: return emptyList()
        val out = ArrayList<LiveGroup>(arr.length())
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i) ?: continue
            val uri = g.optString("uri").trim()
            if (!uri.startsWith("sip:") || !uri.contains('@')) continue
            val members = g.optJSONArray("members")
            val list = ArrayList<String>()
            if (members != null) for (j in 0 until members.length()) {
                members.optString(j).trim().takeIf { it.startsWith("sip:") && it.contains('@') }?.let(list::add)
            }
            out += LiveGroup(uri, g.optString("name").trim().ifEmpty { uri }, list)
        }
        return out
    }

    private companion object {
        const val MAX_BODY = 512 * 1024
    }
}
