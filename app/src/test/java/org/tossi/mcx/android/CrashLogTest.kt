// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrashLogTest {
    @Test
    fun aCrashIsDescribedWithoutIdentities() {
        val inner = IllegalArgumentException("surface of sip:001010100007489@ims is abandoned")
        val e = IllegalStateException("camera 0 failed for 001010100007488", inner)
        val text = CrashLog.describe("mcx-camera", e)
        assertTrue(text.startsWith("Thread mcx-camera"))
        assertTrue(text.contains("java.lang.IllegalStateException") && text.contains("caused by java.lang.IllegalArgumentException"))
        assertTrue(text.contains("***7488") && text.contains("***7489"), text)
        assertFalse(text.contains("0010101000074"), "no IMSI or MCPTT ID in a crash report")
        assertTrue(text.contains("  at "), "where it happened")
    }
}
