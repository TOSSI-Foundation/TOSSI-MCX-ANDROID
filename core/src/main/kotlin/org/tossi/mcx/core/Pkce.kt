// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Proof Key for Code Exchange (RFC 7636), S256 only: the verifier stays in the app, the IdMS sees its hash first. */
object Pkce {
    private val random = SecureRandom()
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    /** A fresh code verifier: 32 random octets, base64url without padding (43 characters, RFC 7636 §4.1). */
    fun verifier(): String = b64.encodeToString(ByteArray(32).also(random::nextBytes))

    /** The S256 challenge of verifier: BASE64URL(SHA-256(ASCII(verifier))) (RFC 7636 §4.2). */
    fun challenge(verifier: String): String {
        require(verifier.length in 43..128 && verifier.all { it.isLetterOrDigit() && it.code < 128 || it in "-._~" }) {
            "a PKCE verifier is 43 to 128 unreserved characters"
        }
        return b64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    }
}
