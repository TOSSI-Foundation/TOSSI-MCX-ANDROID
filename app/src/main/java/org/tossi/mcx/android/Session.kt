// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

/**
 * A signed-in user: the IdMS access token and refresh token (bearer secrets: never logged, never shown) and the
 * MCPTT ID read from the access token. The server checks the tokens; the app uses the ID for display, the expiry for
 * when to renew, and the refresh token to renew without the password ("stay signed in").
 */
class Session(
    val accessToken: String,
    val expiresAtMillis: Long,
    val mcpttId: String,
    val refreshToken: String? = null,
) {
    fun isValid(nowMillis: Long, marginMillis: Long = 0): Boolean = expiresAtMillis - marginMillis > nowMillis

    /** A session that can be renewed without the password (the IdMS gave a refresh token). */
    val renewable: Boolean get() = !refreshToken.isNullOrEmpty()

    override fun toString(): String =
        "Session(mcpttId=${UserIds.mask(mcpttId)}, expiresAtMillis=$expiresAtMillis, renewable=$renewable)"
}
