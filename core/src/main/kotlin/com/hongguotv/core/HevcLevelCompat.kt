// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * Some CDN masters declare HEVC Main@L6.2 (general_level_idc=186) for 1080p30 short-drama
 * episodes. TV SoC decoders that only implement Main@L4.x reject the format at MediaCodec
 * negotiation and stall on a black frame. The declared level is overstated relative to the
 * actual coded resolution/frame rate, so rewriting the single-byte level_idc in hvcC and in
 * VPS/SPS NAL units to L4.0 (120) makes the same bitstream playable without transcoding or
 * changing any box/sample offsets.
 */
object HevcLevelCompat {
    /** HEVC Main tier Level 4.0: 1080p30 fits (MaxFS 2,097,152 luma samples, 24,576 luma samples/s * 30). */
    private const val TARGET_LEVEL = 120
    private const val OVERSTATED_LEVEL = 186
    /** general_constraint_indicator_flags=0, tier=Main, profile_space=0, then level_idc, then two zero bytes. */
    private val LEVEL_SIGNATURE = byteArrayOf(0, 0, 3, 0, OVERSTATED_LEVEL.toByte(), 0, 0)
    private const val LEVEL_INDEX = 4
    private const val CARRY = 32

    /** Rewrites hvcC (and the VPS/SPS NALs it carries) in the prepared decrypted MP4 header. */
    fun patchHeader(header: ByteArray): Boolean {
        var patched = false
        if (header.size < 32 || String(header, 4, 4, Charsets.US_ASCII) != "ftyp") return false
        val moov = MediaCrypto.box(header, header.u32(0).toInt()) ?: return false
        if (moov.type != "moov") return false
        var cursor = moov.body
        while (cursor < moov.end) {
            val trak = MediaCrypto.box(header, cursor, moov.end) ?: break
            cursor = trak.end
            if (trak.type != "trak") continue
            val mdia = MediaCrypto.find(header, "mdia", trak.body, trak.end) ?: continue
            val minf = MediaCrypto.find(header, "minf", mdia.body, mdia.end) ?: continue
            if (MediaCrypto.find(header, "vmhd", minf.body, minf.end) == null) continue
            val stbl = MediaCrypto.find(header, "stbl", minf.body, minf.end) ?: continue
            val stsd = MediaCrypto.find(header, "stsd", stbl.body, stbl.end) ?: continue
            val entry = MediaCrypto.box(header, stsd.body + 8, stsd.end) ?: continue
            val hvcC = MediaCrypto.find(header, "hvcC", entry.start + 8, entry.end) ?: continue
            if (hvcC.end - hvcC.body >= 13 && header[hvcC.body + 12].u() > TARGET_LEVEL) {
                header[hvcC.body + 12] = TARGET_LEVEL.toByte()
                patched = true
            }
            if (patchSignature(header, hvcC.body, hvcC.end)) patched = true
        }
        return patched
    }

    /** Rewrites in-band VPS/SPS level_idc in [data] (the full decrypted range, returned unchanged
     * in length); [carry] holds trailing bytes of the previous range so signatures spanning read
     * boundaries are caught. Returns the new carry. */
    fun patchChunk(data: ByteArray, carry: ByteArray): ByteArray {
        patchSignature(data, 0, data.size, carry)
        return if (data.size >= CARRY) data.copyOfRange(data.size - CARRY, data.size)
        else carry.copyOfRange(maxOf(0, carry.size + data.size - CARRY), carry.size) + data
    }

    private fun patchSignature(data: ByteArray, start: Int, limit: Int,
                               prefix: ByteArray = byteArrayOf()): Boolean {
        val window = prefix + data.copyOfRange(start, limit)
        val sig = LEVEL_SIGNATURE
        var at = 0
        var changed = false
        while (at + sig.size <= window.size) {
            var match = true
            for (k in sig.indices) if (window[at + k] != sig[k]) { match = false; break }
            if (match) {
                val pos = start + at + LEVEL_INDEX - prefix.size
                if (pos in start until limit) {
                    data[pos] = TARGET_LEVEL.toByte()
                    changed = true
                }
                at += sig.size
            } else at++
        }
        return changed
    }
}
