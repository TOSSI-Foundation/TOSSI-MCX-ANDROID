// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext

/**
 * The MCData content server (TS 24.282 FD over HTTP): POST and GET on the IdMS's HTTPS port under /mcdata/files,
 * the access token as the Bearer, TLS 1.3 pinned to the provisioned CA and host like the sign-in. Only URLs of that
 * server are ever downloaded: a file message cannot send this phone anywhere else.
 */
class FilesClient(private val provisioning: Provisioning) {
    class Uploaded(val url: String, val size: Long, val sha256: String?)

    private val verifier = HostnameVerifier { host, session ->
        host.equals(provisioning.idmsHost, ignoreCase = true) &&
            session.protocol == "TLSv1.3" &&
            HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)
    }

    /** Whether url is a file of the provisioned content server (https, its host and port, the files path). */
    fun isOurs(url: String): Boolean = try {
        val u = URI(url)
        val base = URI(provisioning.filesBaseUrl)
        u.scheme == "https" && u.host.equals(base.host, ignoreCase = true) && u.port == base.port &&
            u.rawPath.startsWith(base.rawPath + "/") && u.rawQuery == null && u.rawFragment == null
    } catch (e: Exception) {
        false
    }

    suspend fun upload(session: Session, input: InputStream, length: Long, name: String, type: String): Uploaded =
        withContext(Dispatchers.IO) {
            val conn = open(provisioning.filesBaseUrl, session)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                if (length > 0) conn.setFixedLengthStreamingMode(length) else conn.setChunkedStreamingMode(64 * 1024)
                conn.setRequestProperty("Content-Type", type)
                conn.setRequestProperty("X-File-Name", URLEncoder.encode(name, "UTF-8").replace("+", "%20"))
                conn.outputStream.use { out -> copy(input, out, MAX_FILE) }
                val code = conn.responseCode
                if (code != 201) throw IOException(errorOf(conn, code))
                val text = conn.inputStream.use { String(it.readNBytes(16 * 1024), Charsets.UTF_8) }
                val o = JSONObject(text)
                val url = o.getString("url")
                if (!isOurs(url)) throw IOException("the server answered with another server's URL")
                Uploaded(url, o.optLong("size"), o.optString("sha256").ifEmpty { null })
            } finally {
                conn.disconnect()
            }
        }

    /** Downloads url into out (at most MAX_FILE octets); returns the octets written. */
    suspend fun download(session: Session, url: String, out: OutputStream): Long = withContext(Dispatchers.IO) {
        if (!isOurs(url)) throw IOException("not a file of this server")
        val conn = open(url, session)
        try {
            val code = conn.responseCode
            if (code != 200) throw IOException(errorOf(conn, code))
            conn.inputStream.use { copy(it, out, MAX_FILE) }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String, session: Session): HttpsURLConnection {
        val conn = URL(url).openConnection() as HttpsURLConnection
        conn.sslSocketFactory = provisioning.sslContext.socketFactory
        conn.hostnameVerifier = verifier
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.connectTimeout = 10_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("Authorization", "Bearer " + session.accessToken)
        return conn
    }

    private suspend fun copy(input: InputStream, out: OutputStream, max: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            coroutineContext.ensureActive() // the user cancelled, or the service stopped
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw IOException("file larger than ${max / (1 shl 20)} MiB")
            out.write(buf, 0, n)
        }
        out.flush()
        return total
    }

    private fun errorOf(conn: HttpsURLConnection, code: Int): String = when (code) {
        401 -> "sign in again"
        403 -> "this sign-in may not send files: sign in again"
        404 -> "the file is not there (expired, or not sent to you)"
        413 -> "the file is too large"
        507 -> "the server's file store is full"
        else -> "HTTP $code"
    }

    companion object {
        const val MAX_FILE = 50L shl 20 // the server's default limit
    }
}
