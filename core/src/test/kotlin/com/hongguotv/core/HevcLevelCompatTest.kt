// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class HevcLevelCompatTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun ByteArray.hasSub(pat: ByteArray): Boolean =
        (0..size - pat.size).any { at -> pat.indices.all { k -> this[at + k] == pat[k] } }
    private fun be32(v: Int) = bytes(v ushr 24, v ushr 16, v ushr 8, v)
    private fun box(type: String, body: ByteArray) = be32(body.size + 8) + type.toByteArray(Charsets.US_ASCII) + body

    private fun header(level: Int, includeVps: Boolean): ByteArray {
        val cfg = bytes(1, 1, 0x60) + ByteArray(9) + bytes(level, 0, 0x0f, 0xcf, 0xdf, 0x8f, 0x8f, 0x80, 0, 1, 0x17, 0x04)
        val nalArray = bytes(0, 0, 1, 0, 29) +
            bytes(0x40, 0x01, 0x0c, 0x02, 0xff, 0xff, 0x01, 0x60) +
            bytes(0, 0, 3, 0, 0, 3, 0, 0, 3, 0, 0, 3, 0, level, 0, 0)
        val hvcC = box("hvcC", cfg + (if (includeVps) nalArray else ByteArray(0)))
        val entry = box("hvc1", ByteArray(24) + bytes(0x07, 0x80, 0x04, 0x38) + ByteArray(42) + hvcC)
        val stsd = box("stsd", ByteArray(8) + entry)
        val stbl = box("stbl", stsd)
        val minf = box("minf", box("vmhd", ByteArray(12)) + stbl)
        val mdia = box("mdia", minf)
        val trak = box("trak", mdia)
        return box("ftyp", "isom00000200isom".toByteArray(Charsets.US_ASCII)) + box("moov", trak)
    }

    @Test fun rewritesOverstatedLevelInHvcCAndVps() {
        val data = header(186, includeVps = true)
        assertTrue(HevcLevelCompat.patchHeader(data))
        val track = VideoTracks.videoTrack(data)!!
        assertEquals("hvc1.1.L120", track.codecTag)
        assertTrue(data.hasSub(bytes(0, 0, 3, 0, 120, 0, 0)))
    }

    @Test fun leavesCompatibleHeaderUntouched() {
        val data = header(120, includeVps = false)
        assertFalse(HevcLevelCompat.patchHeader(data))
        assertEquals("hvc1.1.L120", VideoTracks.videoTrack(data)!!.codecTag)
    }

    @Test fun patchesSignatureAcrossChunkBoundaryWithoutChangingLength() {
        val prefix = bytes(0, 0, 3)
        val suffix = bytes(0, 186, 0, 0, 0x11, 0x22)
        val carry = HevcLevelCompat.patchChunk(suffix, prefix)
        assertEquals(prefix.size + suffix.size, carry.size)
        assertEquals(120, suffix[1].toInt())

        val full = bytes(0x99, 0, 0, 3, 0, 186, 0, 0, 0xaa)
        HevcLevelCompat.patchChunk(full, ByteArray(0))
        assertEquals(120, full[5].toInt())
        assertEquals(9, full.size)
    }
}
