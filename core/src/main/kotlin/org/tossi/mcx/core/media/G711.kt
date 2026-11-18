// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.core.media

/** ITU-T G.711 mu-law, table-driven both ways (the encoder's table is indexed by the 14-bit magnitude). */
object G711 {
    private const val BIAS = 0x84
    private const val CLIP = 32635

    private val decodeTable = ShortArray(256) { decodeSlow(it) }

    /** 16-bit sample >> 2 (14 bits magnitude + sign) -> code; built once from the reference encoder. */
    private val encodeTable = ByteArray(1 shl 14) { encodeSlow((it shl 2).toShort()) }

    fun encode(s: Short): Byte {
        val v = s.toInt()
        return if (v >= 0) encodeTable[v shr 2] else (encodeSlowNegative(v))
    }

    fun decode(b: Byte): Short = decodeTable[b.toInt() and 0xff]

    fun encode(src: ShortArray, count: Int, dst: ByteArray, dstOff: Int) {
        for (i in 0 until count) dst[dstOff + i] = encode(src[i])
    }

    fun decode(src: ByteArray, srcOff: Int, count: Int, dst: ShortArray) {
        for (i in 0 until count) dst[i] = decodeTable[src[srcOff + i].toInt() and 0xff]
    }

    // a negative sample: the code of its magnitude with the sign bit cleared (the code is inverted, so sign 1 -> 0)
    private fun encodeSlowNegative(v: Int): Byte {
        val mag = minOf(-v, 32767)
        return (encodeTable[mag shr 2].toInt() and 0x7f).toByte()
    }

    /** The reference encoder (G.711 §2, the Sun/CCITT bias-and-segment form), as cmd/mcx-client muLaw. */
    fun encodeSlow(s: Short): Byte {
        var v = s.toInt()
        var sign = 0
        if (v < 0) {
            sign = 0x80
            v = -v
        }
        v = minOf(v, CLIP) + BIAS
        var exp = 7
        var mask = 0x4000
        while (v and mask == 0 && exp > 0) {
            exp--
            mask = mask shr 1
        }
        val mant = (v shr (exp + 3)) and 0x0f
        return (sign or (exp shl 4) or mant).inv().toByte()
    }

    private fun decodeSlow(code: Int): Short {
        val u = code.inv() and 0xff
        val sign = u and 0x80
        val exp = (u shr 4) and 0x07
        val mant = u and 0x0f
        val mag = (((mant shl 3) + BIAS) shl exp) - BIAS
        return (if (sign != 0) -mag else mag).toShort()
    }
}
