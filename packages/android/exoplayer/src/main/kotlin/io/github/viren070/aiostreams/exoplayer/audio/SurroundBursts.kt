/*
 * Dolby Digital and DTS in IEC 61937 bursts, after Kodi's AEPackIEC61937.cpp.
 *
 * Copyright (C) 2010-2018 Team Kodi
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
package io.github.viren070.aiostreams.exoplayer.audio

import java.nio.ByteBuffer

/** Packs each frame into one burst of the 2-channel track, at the sound's own rate. */
internal abstract class StereoBursts : IecPacker {
    private val full = ArrayDeque<ShortArray>()
    private val spare = ArrayDeque<ShortArray>()

    protected fun queue(words: Int): ShortArray {
        val burst = spare.removeLastOrNull()?.takeIf { it.size == words } ?: ShortArray(words)
        burst.fill(0)
        full.addLast(burst)
        return burst
    }

    protected fun preamble(burst: ShortArray, type: Int, length: Int) {
        burst[0] = 0xF872.toShort()
        burst[1] = 0x4E1F
        burst[2] = type.toShort()
        burst[3] = (length * 8).toShort()
    }

    protected fun copy(unit: ByteArray, length: Int, burst: ShortArray, at: Int) {
        fun byte(i: Int) = unit[i].toInt() and 0xFF
        var to = at
        var from = 0
        while (from + 1 < length) {
            burst[to++] = (byte(from) shl 8 or byte(from + 1)).toShort()
            from += 2
        }
        if (from < length) burst[to] = (byte(from) shl 8).toShort()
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
        const val SPARE = 4
    }
}

internal class Ac3Bursts : StereoBursts() {
    override val samplesPerUnit = SAMPLES

    override fun unitSize(buffer: ByteBuffer): Int {
        val at = buffer.position()
        if (buffer.remaining() < 6) return 0
        fun byte(i: Int) = buffer.get(at + i).toInt() and 0xFF
        // Higher stream ids are Dolby Digital Plus.
        if (byte(0) != 0x0B || byte(1) != 0x77 || byte(5) shr 3 > 10) return 0
        val rate = byte(4) shr 6
        val code = byte(4) and 0x3F
        if (rate == 3 || code shr 1 >= BIT_RATES.size) return 0
        val bitRate = BIT_RATES[code shr 1]
        val words = when (rate) {
            0 -> 2 * bitRate
            1 -> 320 * bitRate / 147 + (code and 1)
            else -> 3 * bitRate
        }
        val size = words * 2
        return if (size > buffer.remaining()) 0 else size
    }

    override fun pack(unit: ByteArray, size: Int): Boolean {
        val burst = queue(SAMPLES * 2)
        // The stream's bit-stream mode goes beside the type.
        preamble(burst, TYPE_AC3 or (unit[5].toInt() and 0x07 shl 8), size)
        copy(unit, size, burst, HEADER_WORDS)
        return true
    }

    private companion object {
        const val SAMPLES = 1536
        const val TYPE_AC3 = 0x01
        const val HEADER_WORDS = 4
        val BIT_RATES = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640)
    }
}

/** DTS's core. Any DTS-HD extension beside it is left out. */
internal class DtsBursts : StereoBursts() {
    override var samplesPerUnit = 512
        private set

    override fun unitSize(buffer: ByteBuffer) = DtsFrames.size(buffer)

    override fun pack(unit: ByteArray, size: Int): Boolean {
        fun byte(i: Int) = unit[i].toInt() and 0xFF
        val samples = ((byte(4) and 0x01 shl 6 or (byte(5) shr 2)) + 1) * 32
        val type = when (samples) {
            512 -> 0x0B
            1024 -> 0x0C
            2048 -> 0x0D
            else -> return false
        }
        val length = DtsFrames.coreSize(byte(5), byte(6), byte(7))
        val words = samples * 2
        // A frame the size of its burst goes as it is, as DTS CDs do.
        val bare = length == words * 2
        if (length > size || (!bare && length > words * 2 - HEADER_BYTES)) return false
        val burst = queue(words)
        if (!bare) preamble(burst, type, length)
        copy(unit, length, burst, if (bare) 0 else HEADER_BYTES / 2)
        samplesPerUnit = samples
        return true
    }

    private companion object {
        const val HEADER_BYTES = 8
    }
}

/** Where DTS frames, a core and any extensions, start and end. */
internal object DtsFrames {
    private const val CORE_SYNC = 0x7FFE8001
    private const val EXTENSION_SYNC = 0x64582025
    private const val MIN_CORE = 96

    /** The size of the frame at the buffer's position, or 0 where there's no whole one. */
    fun size(buffer: ByteBuffer): Int {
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

    fun coreSize(fifth: Int, sixth: Int, seventh: Int) =
        ((fifth and 0x03 shl 12) or (sixth shl 4) or (seventh shr 4)) + 1
}
