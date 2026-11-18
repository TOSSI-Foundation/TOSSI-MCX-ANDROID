// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PkceTest {
    @Test
    fun rfc7636AppendixB() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test
    fun verifiersAreFreshBase64Url() {
        val a = Pkce.verifier()
        assertEquals(43, a.length)
        assertTrue(a.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertNotEquals(a, Pkce.verifier())
        assertEquals(43, Pkce.challenge(a).length)
    }

    @Test
    fun refusesAShortVerifier() {
        assertFailsWith<IllegalArgumentException> { Pkce.challenge("short") }
    }

    @Test
    fun jwtExpiryIsRead() {
        val payload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("{\"sub\":\"x\",\"exp\":1700000000}".toByteArray())
        assertEquals(1_700_000_000_000L, Ids.jwtExpiryMillis("eyJhbGciOiJFUzI1NiJ9.$payload.c2ln"))
        assertEquals(null, Ids.jwtExpiryMillis("not-a-jwt"))
        assertEquals("***7488", Ids.mask("sip:001010100007488@ims.mnc001.mcc001.3gppnetwork.org"))
    }
}
