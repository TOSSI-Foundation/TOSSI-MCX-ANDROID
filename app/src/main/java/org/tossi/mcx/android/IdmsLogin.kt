// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import org.tossi.mcx.core.Pkce
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/** A sign-in failure with a message fit for the user (never quoting secrets). */
open class IdmsException(message: String) : Exception(message)

/** The IdMS refused the refresh token (expired, revoked, account changed): only a sign-in with the password helps. */
class IdmsRenewalRefused(message: String) : IdmsException(message)

/**
 * First-party native sign-in to TossiCore IdMS (TS 33.180 shaped): OIDC authorization code + PKCE S256.
 * POST /authorize with the login form -> 302 to the redirect URI (not followed) carrying code and state ->
 * POST /token with the code verifier -> bearer access token (JWT). All over the pinned TLS 1.3 context.
 */
class IdmsLogin(
    private val provisioning: Provisioning,
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Only the provisioned IdMS host, only TLS 1.3, and the certificate must name it (default verifier). */
    private val verifier = HostnameVerifier { host, session ->
        host.equals(provisioning.idmsHost, ignoreCase = true) &&
            session.protocol == "TLSv1.3" &&
            HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)
    }

    suspend fun login(username: String, password: String): Session = guarded("sign-in") {
        val verifierSecret = Pkce.verifier()
        val state = randomState()
        val code = authorize(username, password, Pkce.challenge(verifierSecret), state)
        val session = exchange(code, verifierSecret)
        AppLog.info("idms signed in", "id=${UserIds.mask(session.mcpttId)} renewable=${session.renewable}")
        session
    }

    /**
     * Renews [session] with its refresh token (RFC 6749 §6): a new access token and a new refresh token, the old one
     * spent. [IdmsRenewalRefused] when the IdMS no longer accepts it; [IdmsException] for a passing problem (network).
     */
    suspend fun refresh(session: Session): Session = guarded("renewal") {
        val rt = session.refreshToken ?: throw IdmsRenewalRefused(SIGNED_OUT)
        val body = form("grant_type" to "refresh_token", "refresh_token" to rt, "client_id" to provisioning.clientId)
        val conn = open("/token")
        try {
            post(conn, body)
            val status = status(conn)
            if (status == 400 || status == 401) {
                failure(conn, status, authorizeStep = false) // read and drop the error body
                throw IdmsRenewalRefused(SIGNED_OUT)
            }
            if (status != 200) throw failure(conn, status, authorizeStep = false)
            val renewed = sessionFrom(JSONObject(readLimited(conn.inputStream)))
            if (!UserIds.sameUser(renewed.mcpttId, session.mcpttId)) {
                AppLog.info("idms renewal: the account's MCPTT ID changed")
            }
            AppLog.info("idms renewed", "id=${UserIds.mask(renewed.mcpttId)}")
            renewed
        } finally {
            body.fill(0)
            conn.disconnect()
        }
    }

    /**
     * Sets a new password (POST /password, the access token as the Bearer). The IdMS then ends every sign-in of the
     * account, this one's too: sign in again with the new password afterwards.
     */
    suspend fun changePassword(session: Session, current: String, new: String): Unit = guarded("password change") {
        val body = form("current_password" to current, "new_password" to new)
        val conn = open("/password")
        conn.setRequestProperty("Authorization", "Bearer " + session.accessToken)
        try {
            post(conn, body)
            when (val status = status(conn)) {
                204, 200 -> AppLog.info("idms password changed")
                401 -> {
                    val err = errorOf(conn)
                    throw IdmsException(if (err == "access_denied") "The current password is wrong." else SIGNED_OUT)
                }
                400 -> throw IdmsException(descriptionOf(conn) ?: "The new password was not accepted.")
                else -> throw failure(conn, status, authorizeStep = false)
            }
        } finally {
            body.fill(0)
            conn.disconnect()
        }
    }

    /** Runs one IdMS exchange on the IO dispatcher and turns network, TLS and parse errors into plain messages. */
    private suspend fun <T> guarded(what: String, block: () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: IdmsException) {
            AppLog.warn("idms $what refused")
            throw e
        } catch (e: SSLException) {
            AppLog.failure("idms tls failed", e)
            throw IdmsException("The sign-in server could not be verified (not signed by the TOSSI Core MCX CA).")
        } catch (e: SocketTimeoutException) {
            AppLog.failure("idms timeout", e)
            throw IdmsException("The sign-in server did not answer in time. Check the data connection.")
        } catch (e: ConnectException) {
            AppLog.failure("idms unreachable", e)
            throw IdmsException("Cannot reach the sign-in server. Check the data connection.")
        } catch (e: NoRouteToHostException) {
            AppLog.failure("idms unreachable", e)
            throw IdmsException("Cannot reach the sign-in server. Check the data connection.")
        } catch (e: UnknownHostException) {
            AppLog.failure("idms unreachable", e)
            throw IdmsException("Cannot reach the sign-in server. Check the data connection.")
        } catch (e: IOException) {
            AppLog.failure("idms network error", e)
            throw IdmsException("Network error during sign-in. Try again.")
        } catch (e: JSONException) {
            AppLog.failure("idms bad answer", e)
            throw IdmsException(UNREADABLE)
        } catch (e: IllegalArgumentException) { // a malformed percent-escape in the redirect
            AppLog.failure("idms bad answer", e)
            throw IdmsException(UNREADABLE)
        }
    }

    private fun authorize(username: String, password: String, challenge: String, state: String): String {
        val body = form(
            "response_type" to "code",
            "client_id" to provisioning.clientId,
            "redirect_uri" to provisioning.redirectUri,
            "scope" to SCOPE,
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "username" to username,
            "password" to password,
        )
        val conn = open("/authorize")
        try {
            post(conn, body)
            val status = status(conn)
            if (status == 302 || status == 303) {
                val location = conn.getHeaderField("Location") ?: throw IdmsException(UNREADABLE)
                return codeFrom(location, state)
            }
            throw failure(conn, status, authorizeStep = true)
        } finally {
            body.fill(0)
            conn.disconnect()
        }
    }

    private fun exchange(code: String, codeVerifier: String): Session {
        val body = form(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to provisioning.redirectUri,
            "client_id" to provisioning.clientId,
            "code_verifier" to codeVerifier,
        )
        val conn = open("/token")
        try {
            post(conn, body)
            val status = status(conn)
            if (status != 200) throw failure(conn, status, authorizeStep = false)
            return sessionFrom(JSONObject(readLimited(conn.inputStream)))
        } finally {
            body.fill(0)
            conn.disconnect()
        }
    }

    /** A token answer: access token (Bearer, expires_in), its MCPTT ID, and the refresh token when there is one. */
    private fun sessionFrom(json: JSONObject): Session {
        val token = json.optString("access_token")
        if (token.isEmpty() || token.length > MAX_TOKEN) throw IdmsException(UNREADABLE)
        if (!json.optString("token_type").equals("Bearer", ignoreCase = true)) throw IdmsException(UNREADABLE)
        val expiresIn = json.optLong("expires_in", 0)
        if (expiresIn <= 0) throw IdmsException(UNREADABLE)
        val refresh = json.optString("refresh_token").takeIf { it.isNotEmpty() && it.length <= MAX_TOKEN }
        // the local clock may be off; the relative lifetime is what the app can rely on (the server enforces exp)
        val expiresAt = clock() + expiresIn.coerceAtMost(MAX_LIFETIME_S) * 1000
        return Session(token, expiresAt, mcpttIdOf(token), refresh)
    }

    private fun errorBody(conn: HttpsURLConnection): JSONObject? = try {
        conn.errorStream?.let { JSONObject(readLimited(it)) }
    } catch (e: Exception) {
        null
    }

    private fun errorOf(conn: HttpsURLConnection): String = errorBody(conn)?.optString("error").orEmpty()

    /** The IdMS's own description of a refusal, kept to plain text. */
    private fun descriptionOf(conn: HttpsURLConnection): String? =
        errorBody(conn)?.optString("error_description")
            ?.filter { it.isLetterOrDigit() || it in " .,-'" }?.take(120)?.takeIf { it.isNotBlank() }
            ?.replaceFirstChar { it.uppercase() }

    /** The redirect must be exactly our redirect URI; state must match ours (CSRF / mix-up defence). */
    private fun codeFrom(location: String, expectedState: String): String {
        val prefix = provisioning.redirectUri + "?"
        if (!location.startsWith(prefix)) throw IdmsException("The sign-in server redirected to an unexpected address.")
        val params = query(location.substring(prefix.length).substringBefore('#'))
        params["error"]?.let { throw IdmsException(oauthError(it, authorizeStep = true)) }
        // RFC 9207: when the IdMS names itself, it must be the provisioned one (mix-up defence)
        params["iss"]?.let {
            if (it.trimEnd('/') != provisioning.idmsBaseUrl) throw IdmsException("The answer came from another sign-in server.")
        }
        val state = params["state"] ?: throw IdmsException(UNREADABLE)
        if (!MessageDigest.isEqual(state.toByteArray(), expectedState.toByteArray())) {
            throw IdmsException("The sign-in answer does not belong to this request. Try again.")
        }
        val code = params["code"]
        if (code.isNullOrEmpty() || code.length > MAX_CODE) throw IdmsException(UNREADABLE)
        return code
    }

    /** Reads mcptt_id from the JWT payload. Not a security decision: the server verifies the signature. */
    private fun mcpttIdOf(token: String): String {
        val parts = token.split('.')
        if (parts.size != 3) throw IdmsException(UNREADABLE)
        val payload = try {
            JSONObject(String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8))
        } catch (e: IllegalArgumentException) {
            throw IdmsException(UNREADABLE)
        }
        val id = payload.optString("mcptt_id")
        if (!(id.startsWith("sip:") || id.startsWith("sips:")) || !id.contains('@')) {
            throw IdmsException("This account has no MCPTT ID. Ask the operator to provision it.")
        }
        return id
    }

    private fun open(path: String): HttpsURLConnection {
        val conn = URL(provisioning.idmsBaseUrl + path).openConnection() as HttpsURLConnection
        conn.sslSocketFactory = provisioning.sslContext.socketFactory
        conn.hostnameVerifier = verifier
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Cache-Control", "no-store")
        return conn
    }

    private fun post(conn: HttpsURLConnection, body: ByteArray) {
        conn.setFixedLengthStreamingMode(body.size)
        conn.outputStream.use { it.write(body) }
    }

    /** Some HTTP stacks throw on a 401 without a challenge header; treat that as the 401 it is. */
    private fun status(conn: HttpsURLConnection): Int = try {
        conn.responseCode
    } catch (e: IOException) {
        if (e.message?.contains("authentication challenge", ignoreCase = true) == true) 401 else throw e
    }

    private fun failure(conn: HttpsURLConnection, status: Int, authorizeStep: Boolean): IdmsException {
        val body = try {
            conn.errorStream?.let { readLimited(it) }.orEmpty()
        } catch (e: IOException) {
            ""
        }
        val error = try {
            JSONObject(body).optString("error")
        } catch (e: JSONException) {
            ""
        }
        if (status == 429) { // locked out for a while: say how long when the server tells
            val wait = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it in 1..86_400 }
            return IdmsException(
                if (wait != null) "Too many sign-in attempts. Wait $wait s and try again."
                else "Too many sign-in attempts. Wait a minute and try again.",
            )
        }
        if (error.isNotEmpty()) return IdmsException(oauthError(error, authorizeStep))
        return IdmsException(
            when {
                status == 401 || status == 403 -> if (authorizeStep) BAD_CREDENTIALS else "The sign-in was not accepted. Try again."
                status >= 500 -> "The sign-in server has a problem (HTTP $status). Try again later."
                status == 200 && authorizeStep -> BAD_CREDENTIALS
                status == 400 -> "The sign-in request was rejected (HTTP 400)."
                else -> "Unexpected answer from the sign-in server (HTTP $status)."
            },
        )
    }

    private fun oauthError(code: String, authorizeStep: Boolean): String = when (code) {
        "access_denied", "invalid_credentials", "login_required" -> BAD_CREDENTIALS
        "invalid_grant" -> if (authorizeStep) BAD_CREDENTIALS else "The sign-in code was not accepted. Try again."
        "invalid_client", "unauthorized_client", "invalid_redirect_uri" -> "This app is not registered with TOSSI Core IdMS."
        "invalid_scope" -> "This account may not use MCPTT."
        "temporarily_unavailable", "server_error" -> "The sign-in server is busy. Try again later."
        "slow_down", "too_many_requests" -> "Too many sign-in attempts. Wait a minute and try again."
        else -> "Sign-in failed (${code.filter { it.isLetterOrDigit() || it == '_' }.take(40)})."
    }

    private fun randomState(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        const val SCOPE = "openid 3gpp:mcptt:ptt_server 3gpp:mc:data_service" // PTT, and MCData (TS 33.180)
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_BODY = 64 * 1024
        private const val MAX_TOKEN = 8 * 1024
        private const val MAX_CODE = 2 * 1024
        private const val MAX_LIFETIME_S = 24L * 3600
        private const val BAD_CREDENTIALS = "Wrong username or password."
        private const val UNREADABLE = "The sign-in server sent an unexpected answer."
        private const val SIGNED_OUT = "Your sign-in has ended. Sign in again."

        private fun form(vararg fields: Pair<String, String>): ByteArray =
            fields.joinToString("&") { (k, v) -> URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8") }
                .toByteArray(Charsets.UTF_8)

        /** application/x-www-form-urlencoded query; a repeated parameter is refused (parameter pollution). */
        private fun query(q: String): Map<String, String> {
            val out = HashMap<String, String>()
            if (q.isEmpty()) return out
            for (part in q.split('&')) {
                if (part.isEmpty()) continue
                val k = URLDecoder.decode(part.substringBefore('='), "UTF-8")
                val v = URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
                if (out.put(k, v) != null) throw IdmsException(UNREADABLE)
            }
            return out
        }

        private fun readLimited(stream: InputStream): String = stream.use { s ->
            val buf = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (true) {
                val n = s.read(chunk)
                if (n < 0) break
                if (buf.size() + n > MAX_BODY) throw IdmsException(UNREADABLE)
                buf.write(chunk, 0, n)
            }
            buf.toString("UTF-8")
        }
    }
}
