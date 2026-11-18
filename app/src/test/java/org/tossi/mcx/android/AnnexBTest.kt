// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class AnnexBTest {
    @Test
    fun theEncodersOutputIsCutIntoItsNalUnits() {
        val sps = byteArrayOf(0x67, 0x42, 0, 0x1f)
        val pps = byteArrayOf(0x68, 0x01)
        val idr = byteArrayOf(0x65, 1, 0, 0, 2, 3) // "00 00" inside a NAL (no 01 after it) stays in it
        val stream = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 1) + pps + byteArrayOf(0, 0, 0, 1) + idr
        val nals = CameraVideoSource.splitAnnexB(stream)
        assertEquals(3, nals.size)
        assertContentEquals(sps, nals[0])
        assertContentEquals(pps, nals[1])
        assertContentEquals(idr, nals[2])
        assertEquals(0, CameraVideoSource.splitAnnexB(ByteArray(0)).size)
    }
}
