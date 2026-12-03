// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SetupCodeTest {
    private val json = """{"sipHost":"192.0.2.10","sipPort":5071}"""

    @Test
    fun aPastedCodeGivesTheProvisioningBack() {
        assertEquals(json, SetupCode.decode(SetupCode.encode(json)))
    }

    @Test
    fun spacesAndLineBreaksOfACopiedCodeDoNotMatter() {
        val code = SetupCode.encode(json)
        val broken = "  " + code.chunked(20).joinToString("\n ") + "\n"
        assertEquals(json, SetupCode.decode(broken))
    }

    @Test
    fun aLinkFromAQrCodeGivesTheSame() {
        val body = SetupCode.encode(json).removePrefix(SetupCode.PREFIX)
        assertEquals(json, SetupCode.decode("${SetupCode.SCHEME}:v1?c=$body"))
    }

    @Test
    fun anythingElseIsRefusedWithAReason() {
        assertFailsWith<SetupCode.Invalid> { SetupCode.decode("") }
        assertFailsWith<SetupCode.Invalid> { SetupCode.decode("https://example.org/?c=abc") }
        assertFailsWith<SetupCode.Invalid> { SetupCode.decode("${SetupCode.SCHEME}:v1?x=abc") }
        assertFailsWith<SetupCode.Invalid> { SetupCode.decode(SetupCode.PREFIX + "%%%not-base64") }
        val notJson = SetupCode.PREFIX + java.util.Base64.getUrlEncoder().encodeToString("hello".toByteArray())
        assertFailsWith<SetupCode.Invalid> { SetupCode.decode(notJson) }
        val tooLong = SetupCode.PREFIX + "A".repeat(SetupCode.MAX_CHARS)
        assertTrue(assertFailsWith<SetupCode.Invalid> { SetupCode.decode(tooLong) }.message!!.contains("too long"))
    }
}
