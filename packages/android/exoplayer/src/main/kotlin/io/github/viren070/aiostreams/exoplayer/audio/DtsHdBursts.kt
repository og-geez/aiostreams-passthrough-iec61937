/*
 * DTS-HD in IEC 61937 bursts, after Kodi's AEPackIEC61937.cpp and AEBitstreamPacker.cpp.
 *
 * Copyright (C) 2010-2018 Team Kodi
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
package io.github.viren070.aiostreams.exoplayer.audio

import java.nio.ByteBuffer

/**
 * Packs DTS-HD frames, a core and its extension, into one burst each. Master Audio and
 * DTS:X need the whole 8-channel rate, and High Resolution is valid at it too.
 */
internal class DtsHdBursts(private val trackRate: Int) : IecPacker {
    private val full = ArrayDeque<ShortArray>()
    private val spare = ArrayDeque<ShortArray>()

    override var samplesPerUnit = 512
        private set

    override fun unitSize(buffer: ByteBuffer): Int {
        val at = buffer.position()
        val remaining = buffer.remaining()
        fun byte(i: Int) = buffer.get(at + i).toInt() and 0xFF
        fun syncs(i: Int, sync: Int) = i + 10 <= remaining &&
            (byte(i) shl 24 or (byte(i + 1) shl 16) or (byte(i + 2) shl 8) or byte(i + 3)) == sync

        if (!syncs(0, CORE_SYNC)) return 0
        var size = coreSize(byte(5), byte(6), byte(7))
        if (size < MIN_CORE) return 0
        while (syncs(size, EXTENSION_SYNC)) {
            val wide = byte(size + 5) and 0x20 != 0
            size += 1 + if (wide) {
                (byte(size + 6) and 0x01 shl 19) or (byte(size + 7) shl 11) or (byte(size + 8) shl 3) or
                    (byte(size + 9) shr 5)
            } else {
                (byte(size + 6) and 0x1F shl 11) or (byte(size + 7) shl 3) or (byte(size + 8) shr 5)
            }
        }
        return if (size > remaining) 0 else size
    }

    override fun pack(unit: ByteArray, size: Int): Boolean {
        fun byte(i: Int) = unit[i].toInt() and 0xFF
        val samples = ((byte(4) and 0x01 shl 6 or (byte(5) shr 2)) + 1) * 32
        val rate = RATES[byte(8) and 0x3C shr 2]
        if (rate == 0) return false
        // The burst's length in stereo frames of 16 bits, which names its type too.
        val period = (trackRate.toLong() * 4 * samples / rate).toInt()
        if (period !in 512..8192 || period.countOneBits() != 1) return false
        val words = period * 2

        var length = size
        val room = words * 2 - HEADER_BYTES - PREFIX_BYTES
        // A frame too large for its burst goes out as the core alone.
        if (length > room) length = coreSize(byte(5), byte(6), byte(7))
        if (length > room || length > size) return false

        val burst = spare.removeLastOrNull()?.takeIf { it.size == words } ?: ShortArray(words)
        burst.fill(0)
        burst[0] = 0xF872.toShort()
        burst[1] = 0x4E1F
        burst[2] = (TYPE_DTS_HD or (period.countTrailingZeroBits() - 9 shl 8)).toShort()
        burst[3] = (((PREFIX_BYTES + length + 0x17) and 0x0F.inv()) - 0x08).toShort()
        burst[4] = 0x0100
        burst[8] = 0xFEFE.toShort()
        burst[9] = length.toShort()
        var to = (HEADER_BYTES + PREFIX_BYTES) / 2
        var from = 0
        while (from + 1 < length) {
            burst[to++] = (byte(from) shl 8 or byte(from + 1)).toShort()
            from += 2
        }
        if (from < length) burst[to] = (byte(from) shl 8).toShort()

        samplesPerUnit = samples
        full.addLast(burst)
        return true
    }

    override fun poll(): ShortArray? = full.removeFirstOrNull()

    override fun recycle(burst: ShortArray) {
        if (spare.size < SPARE) spare.addLast(burst)
    }

    override fun finish() {}

    override fun reset() {
        while (full.isNotEmpty()) recycle(full.removeFirst())
    }

    private fun coreSize(fifth: Int, sixth: Int, seventh: Int) =
        ((fifth and 0x03 shl 12) or (sixth shl 4) or (seventh shr 4)) + 1

    private companion object {
        const val CORE_SYNC = 0x7FFE8001
        const val EXTENSION_SYNC = 0x64582025
        const val TYPE_DTS_HD = 0x11
        const val HEADER_BYTES = 8
        const val PREFIX_BYTES = 12
        const val MIN_CORE = 96
        const val SPARE = 4
        val RATES = intArrayOf(0, 8000, 16000, 32000, 0, 0, 11025, 22050, 44100, 0, 0, 12000, 24000, 48000, 96000, 192000)
    }
}
