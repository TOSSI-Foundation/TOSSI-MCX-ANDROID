// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.tossi.mcx.core.ClientConfig
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URISyntaxException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** A group the user can join, as provisioned (until a group management server provides them). */
data class McxContact(val uri: String, val name: String)

data class McxGroup(val uri: String, val name: String)

open class ProvisioningException(message: String) : Exception(message)

/** No server yet: the app asks for the site's setup code (SetupCode) instead of failing. */
class NotProvisioned : ProvisioningException("This phone is not connected to a TOSSI Core MCX yet")

/**
 * The provisioning of this app: where TossiCore MCX and its IdMS are, which groups exist, and the one CA the app
 * trusts. Nothing here is secret; the CA is public. It comes from the site's setup code (SetupCode, kept in the
 * app's private files), else from a build for one site (assets/provisioning.json); without either: NotProvisioned.
 */
class Provisioning private constructor(
    val sipHost: String,
    val sipPort: Int,
    val idmsBaseUrl: String,
    val clientId: String,
    val redirectUri: String,
    val domain: String,
    val mcpttPsi: String,
    val groups: List<McxGroup>,
    private val caCertificates: List<X509Certificate>,
    val contacts: List<McxContact>, // people a private call may go to (optional in the file)
    /**
     * A rugged phone's PTT key that the phone's own software announces as broadcasts ("pttIntents": {"down": [...],
     * "up": [...]}: the maker's action names). Off when absent: ANY app on the phone can send such a broadcast, and
     * would switch the microphone on air, so only a managed fleet's provisioning turns it on.
     */
    val pttDownActions: List<String> = emptyList(),
    val pttUpActions: List<String> = emptyList(),
) {
    /** The host of the IdMS URL: the only name the HTTPS hostname verifier accepts. */
    val idmsHost: String = URI(idmsBaseUrl).host

    /** Where the group list is (internal/gms): the IdMS's origin + /gms, on the same HTTPS port and certificate. */
    val gmsBaseUrl: String = URI(idmsBaseUrl).let { URI(it.scheme, null, it.host, it.port, "/gms", null, null).toString() }

    /** The MCData content server (files of file messages): the IdMS's origin + /mcdata/files. */
    val filesBaseUrl: String = URI(idmsBaseUrl).let { URI(it.scheme, null, it.host, it.port, "/mcdata/files", null, null).toString() }

    /** TLS 1.3 with ONLY the provisioned CA as trust anchor: no system or user CAs. */
    val sslContext: SSLContext by lazy { pinnedContext(caCertificates) }

    fun clientConfig(): ClientConfig = ClientConfig(sipHost = sipHost, sipPort = sipPort, domain = domain, mcpttPsi = mcpttPsi)

    fun groupName(uri: String): String = groups.firstOrNull { it.uri == uri }?.name ?: uri

    fun isProvisionedGroup(uri: String): Boolean = groups.any { it.uri == uri }

    companion object {
        const val ASSET = "provisioning.json"
        const val STORED = "provisioning.json" // in the app's private files: from a setup code

        /** The provisioning a setup code names, checked as strictly as a stored one; nothing is kept. */
        fun preview(code: String): Provisioning = parse(SetupCode.decode(code))

        /** Checks the setup code, then keeps it (written whole, then renamed: never half a file). */
        fun save(context: Context, code: String): Provisioning {
            val json = SetupCode.decode(code)
            val p = parse(json)
            val dir = context.applicationContext.filesDir
            val tmp = java.io.File(dir, "$STORED.new")
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(java.io.File(dir, STORED))) throw ProvisioningException("the provisioning could not be kept")
            synchronized(this) { cached = p }
            return p
        }

        /** Forgets the server set from a setup code (Change server); a build for one site keeps its own. */
        fun reset(context: Context) {
            java.io.File(context.applicationContext.filesDir, STORED).delete()
            synchronized(this) { cached = null }
        }
        private const val MAX_BYTES = 256 * 1024

        @Volatile private var cached: Provisioning? = null

        /** Reads and validates the asset once per process. Call off the main thread the first time. */
        fun load(context: Context): Provisioning {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                val stored = java.io.File(context.applicationContext.filesDir, STORED)
                val bytes = if (stored.isFile) {
                    if (stored.length() > MAX_BYTES) throw ProvisioningException("the stored provisioning is too large")
                    stored.readBytes()
                } else {
                    try {
                        context.applicationContext.assets.open(ASSET).use { it.readBytes() }
                    } catch (e: java.io.IOException) {
                        throw NotProvisioned() // a build for every site: the user gives the setup code
                    }
                }
                if (bytes.size > MAX_BYTES) throw ProvisioningException("$ASSET is too large")
                return parse(String(bytes, Charsets.UTF_8)).also { cached = it }
            }
        }

        fun parse(json: String): Provisioning {
            val o = try {
                JSONObject(json)
            } catch (e: JSONException) {
                throw ProvisioningException("$ASSET is not valid JSON")
            }
            val sipHost = host(text(o, "sipHost"), "sipHost")
            val sipPort = port(o)
            val idmsBaseUrl = idmsUrl(text(o, "idmsBaseUrl"))
            val clientId = text(o, "clientId")
            val redirectUri = redirect(text(o, "redirectUri"))
            val domain = host(text(o, "domain"), "domain")
            val mcpttPsi = sipUri(text(o, "mcpttPsi"), "mcpttPsi")
            val groups = groups(o)
            val cas = certificates(text(o, "caPem"))
            val ptt = o.optJSONObject("pttIntents")
            return Provisioning(sipHost, sipPort, idmsBaseUrl, clientId, redirectUri, domain, mcpttPsi, groups, cas, contacts(o),
                actions(ptt, "down"), actions(ptt, "up"))
        }

        private fun text(o: JSONObject, key: String): String {
            val v = if (o.has(key) && !o.isNull(key)) o.get(key) else null
            if (v !is String || v.isBlank()) throw ProvisioningException("$ASSET: \"$key\" must be a non-empty string")
            return v.trim()
        }

        private fun port(o: JSONObject): Int {
            val v = if (o.has("sipPort")) o.get("sipPort") else null
            val p = (v as? Number)?.toInt() ?: throw ProvisioningException("$ASSET: \"sipPort\" must be a number")
            if (p !in 1..65535) throw ProvisioningException("$ASSET: \"sipPort\" out of range")
            return p
        }

        private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")
        private val IPV6 = Regex("""^[0-9A-Fa-f:.]{2,45}$""")
        private val DNS = Regex("""^[A-Za-z0-9]([A-Za-z0-9-]{0,62})(\.[A-Za-z0-9]([A-Za-z0-9-]{0,62}))*$""")

        private fun host(v: String, key: String): String {
            val ok = IPV4.matches(v) || (v.contains(':') && IPV6.matches(v)) || DNS.matches(v)
            if (!ok) throw ProvisioningException("$ASSET: \"$key\" is not a host name or IP address")
            return v
        }

        private fun idmsUrl(v: String): String {
            val u = try {
                URI(v)
            } catch (e: URISyntaxException) {
                throw ProvisioningException("$ASSET: \"idmsBaseUrl\" is not a URL")
            }
            if (u.scheme != "https") throw ProvisioningException("$ASSET: \"idmsBaseUrl\" must be https")
            val h = u.host ?: throw ProvisioningException("$ASSET: \"idmsBaseUrl\" has no host")
            host(h.removePrefix("[").removeSuffix("]"), "idmsBaseUrl host")
            if (u.rawUserInfo != null || u.rawQuery != null || u.rawFragment != null) {
                throw ProvisioningException("$ASSET: \"idmsBaseUrl\" must not carry user info, query or fragment")
            }
            return v.trimEnd('/')
        }

        /** A private-use URI scheme redirect (RFC 8252 section 7.1): never http(s), compared exactly on return. */
        private fun redirect(v: String): String {
            val u = try {
                URI(v)
            } catch (e: URISyntaxException) {
                throw ProvisioningException("$ASSET: \"redirectUri\" is not a URI")
            }
            val scheme = u.scheme ?: throw ProvisioningException("$ASSET: \"redirectUri\" has no scheme")
            if (scheme == "http" || scheme == "https" || !scheme.contains('.')) {
                throw ProvisioningException("$ASSET: \"redirectUri\" must use a reverse-domain private scheme")
            }
            if (u.rawQuery != null || u.rawFragment != null) {
                throw ProvisioningException("$ASSET: \"redirectUri\" must not carry a query or fragment")
            }
            return v
        }

        private fun sipUri(v: String, key: String): String {
            val ok = (v.startsWith("sip:") || v.startsWith("sips:")) && v.indexOf('@') > v.indexOf(':') + 1 &&
                v.none { it.isWhitespace() || it == '<' || it == '>' || it == '"' }
            if (!ok) throw ProvisioningException("$ASSET: \"$key\" is not a SIP URI with a user part")
            return v
        }

        private fun groups(o: JSONObject): List<McxGroup> {
            val arr: JSONArray = o.optJSONArray("groups") ?: throw ProvisioningException("$ASSET: \"groups\" must be a list")
            val out = LinkedHashMap<String, McxGroup>()
            for (i in 0 until arr.length()) {
                val g = arr.optJSONObject(i) ?: throw ProvisioningException("$ASSET: groups[$i] must be an object")
                val uri = sipUri(text(g, "uri"), "groups[$i].uri")
                val name = g.optString("name").trim().ifEmpty { uri }
                out.putIfAbsent(uri, McxGroup(uri, name))
            }
            return out.values.toList()
        }

        private val ACTION = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""")

        /** The broadcast actions of "pttIntents"."down" or "up": Java-style names only. */
        private fun actions(o: JSONObject?, key: String): List<String> {
            val arr = o?.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).map { i ->
                arr.optString(i).trim().takeIf { ACTION.matches(it) && it.length <= 200 }
                    ?: throw ProvisioningException("$ASSET: pttIntents.$key[$i] is not an intent action")
            }.distinct()
        }

        /** "contacts": [{"uri", "name"}], optional: who a private call can be made to from the contact list. */
        private fun contacts(o: JSONObject): List<McxContact> {
            val arr = o.optJSONArray("contacts") ?: return emptyList()
            val out = LinkedHashMap<String, McxContact>()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: throw ProvisioningException("$ASSET: contacts[$i] must be an object")
                val uri = sipUri(text(c, "uri"), "contacts[$i].uri")
                out.putIfAbsent(uri, McxContact(uri, c.optString("name").trim().ifEmpty { uri }))
            }
            return out.values.toList()
        }

        private fun certificates(pem: String): List<X509Certificate> {
            val certs = try {
                CertificateFactory.getInstance("X.509")
                    .generateCertificates(ByteArrayInputStream(pem.toByteArray(Charsets.US_ASCII)))
                    .map { it as X509Certificate }
            } catch (e: CertificateException) {
                throw ProvisioningException("$ASSET: \"caPem\" is not a PEM certificate")
            }
            if (certs.isEmpty()) throw ProvisioningException("$ASSET: \"caPem\" holds no certificate")
            if (certs.any { it.basicConstraints < 0 }) throw ProvisioningException("$ASSET: \"caPem\" is not a CA certificate")
            return certs
        }

        private fun pinnedContext(cas: List<X509Certificate>): SSLContext {
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            cas.forEachIndexed { i, c -> store.setCertificateEntry("tossi-mcx-ca-$i", c) }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            return SSLContext.getInstance("TLSv1.3").apply { init(null, tmf.trustManagers, SecureRandom()) }
        }
    }
}
