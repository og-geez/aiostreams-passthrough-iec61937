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

    override fun unitSize(buffer: ByteBuffer) = DtsFrames.size(buffer)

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
        if (length > room) length = DtsFrames.coreSize(byte(5), byte(6), byte(7))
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

    private companion object {
        const val TYPE_DTS_HD = 0x11
        const val HEADER_BYTES = 8
        const val PREFIX_BYTES = 12
        const val SPARE = 4
        val RATES = intArrayOf(0, 8000, 16000, 32000, 0, 0, 11025, 22050, 44100, 0, 0, 12000, 24000, 48000, 96000, 192000)
    }
}
