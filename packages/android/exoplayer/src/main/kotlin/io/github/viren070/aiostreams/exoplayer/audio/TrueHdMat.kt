/*
 * A Kotlin port of Kodi's TrueHD MAT packer (xbmc/cores/AudioEngine/Utils/PackerMAT.cpp)
 * and its IEC 61937 TrueHD framing (AEPackIEC61937.cpp).
 *
 * Copyright (C) 2010-2024 Team Kodi
 * Copyright (C) 2010-2021 Hendrik Leppkes
 * SPDX-License-Identifier: GPL-2.0-or-later
 *
 * The seamless-branch handling is derived, through Kodi, from LAV Filters by Hendrik Leppkes.
 */
package io.github.viren070.aiostreams.exoplayer.audio

import java.nio.ByteBuffer

/**
 * Packs TrueHD access units into IEC 61937 bursts, 20 ms each, as the 16-bit words
 * of an 8-channel track at four times the sound's base rate.
 */
internal class TrueHdMat : IecPacker {
    private var started = false
    private var rateBits = 0
    private var outputTiming = 0
    private var outputTimingValid = false
    private var previousTime = 0
    private var previousTimeValid = false
    private var frameSize = 0
    private var previousFrameSize = 0
    private var padding = 0
    private var outputOffset = 0

    private val mat = ByteArray(MAT_SIZE)
    private var count = 0
    private val full = ArrayDeque<ShortArray>()
    private val spare = ArrayDeque<ShortArray>()

    /** Samples in one access unit, known from the first one packed. */
    override val samplesPerUnit get() = 40 shl (rateBits and 7)

    override fun unitSize(buffer: ByteBuffer): Int {
        if (buffer.remaining() < 2) return 0
        val at = buffer.position()
        val size = ((buffer.get(at).toInt() and 0x0F shl 8) or (buffer.get(at + 1).toInt() and 0xFF)) * 2
        return if (size < 10 || size > buffer.remaining()) 0 else size
    }

    override fun reset() {
        clearState()
        count = 0
        while (full.isNotEmpty()) recycle(full.removeFirst())
    }

    private fun clearState() {
        started = false
        rateBits = 0
        outputTiming = 0
        outputTimingValid = false
        previousTime = 0
        previousTimeValid = false
        frameSize = 0
        previousFrameSize = 0
        padding = 0
        outputOffset = 0
    }

    /** The next finished burst, to hand back through [recycle]. */
    override fun poll(): ShortArray? = full.removeFirstOrNull()

    override fun recycle(burst: ShortArray) {
        if (spare.size < SPARE) spare.addLast(burst)
    }

    /** Takes the access unit of [size] bytes. False for one dropped, as those before the first major sync are. */
    override fun pack(unit: ByteArray, size: Int): Boolean {
        if (size < 10) return false
        val majorSync = word(unit, 4) == 0xF872 && word(unit, 6) == 0x6FBA
        var parsedTiming = -1
        if (majorSync) {
            val info = parseMajorSync(unit, size)
            rateBits = info?.rateBits ?: (unit[8].toInt() and 0xFF shr 4)
            parsedTiming = info?.outputTiming ?: -1
        } else if (!previousTimeValid) {
            return false
        }

        val time = word(unit, 2)
        var space = 0
        val samples = samplesPerUnit
        val perSample = 64 shr (rateBits and 7)
        outputTiming = (outputTiming + samples) and 0xFFFF

        if (parsedTiming >= 0) {
            // A jump in the output timing is a seamless branch: its padding carries over.
            if (outputTimingValid && parsedTiming != outputTiming) {
                previousTimeValid = false
                space = samples * perSample
                val offset = outputOffsetOf(parsedTiming, samples, time)
                if (outputOffset >= offset) padding += (outputOffset - offset) * perSample
            }
            outputTiming = parsedTiming
            outputTimingValid = true
        }

        if (previousTimeValid) space = ((time - previousTime) and 0xFFFF) * perSample
        if (space < previousFrameSize) space = (previousFrameSize + perSample - 1) and (perSample - 1).inv()
        padding += space - previousFrameSize

        // A wild jump in the frame time, as a seek gives, starts over.
        if (padding > MAT_SIZE * 5) {
            clearState()
            started = true
            count = 0
            return false
        }

        if (outputTimingValid) outputOffset = outputOffsetOf(outputTiming, samples, time)
        previousTime = time
        previousTimeValid = true

        if (count == 0) {
            writeHeader()
            if (!started) {
                started = true
                frameSize = START_CODE.size
            }
        }

        while (padding > 0) {
            writePadding()
            if (count == MAT_SIZE) {
                flush()
                writeHeader()
            }
        }

        var remaining = fill(unit, 0, size, false)
        if (remaining != 0 || count == MAT_SIZE) {
            flush()
            if (remaining != 0) {
                writeHeader()
                remaining = fill(unit, size - remaining, remaining, false)
            }
        }

        previousFrameSize = frameSize
        frameSize = 0
        return true
    }

    /** Pads out and queues the burst part-filled at the end of a stream. */
    override fun finish() {
        if (count == 0) return
        while (count < MAT_SIZE) fill(null, 0, MAT_SIZE - count, true)
        flush()
    }

    private fun outputOffsetOf(timing: Int, samples: Int, time: Int): Int {
        var previousOutput = (timing - samples) and 0xFFFF
        if (previousOutput < time) previousOutput += 0x10000
        return previousOutput - time
    }

    private fun writeHeader() {
        mat.fill(0, 0, BURST_HEADER)
        START_CODE.copyInto(mat, BURST_HEADER)
        val size = BURST_HEADER + START_CODE.size
        count = size
        frameSize += size
        // The header counts towards the padding due.
        if (padding > 0) {
            if (padding > size) {
                padding -= size
                frameSize = 0
            } else {
                frameSize = size - padding
                padding = 0
            }
        }
    }

    private fun writePadding() {
        val remaining = fill(null, 0, padding, true)
        if (remaining >= 0) {
            padding = remaining
            frameSize = 0
        } else {
            padding = 0
            frameSize = -remaining
        }
    }

    private fun append(data: ByteArray?, offset: Int, size: Int) {
        if (data == null) mat.fill(0, count, count + size) else data.copyInto(mat, count, offset, offset + size)
        frameSize += size
        count += size
    }

    /** Writes `data`, or zeros for null, around the MAT's fixed codes. Returns what didn't fit. */
    private fun fill(data: ByteArray?, offset: Int, size: Int, isPadding: Boolean): Int {
        if (count >= LIMIT) return size
        var remaining = size
        if (count <= MIDDLE && count + size > MIDDLE) {
            val before = MIDDLE - count
            append(data, offset, before)
            remaining -= before
            append(MIDDLE_CODE, 0, MIDDLE_CODE.size)
            if (isPadding) remaining -= MIDDLE_CODE.size
            if (remaining > 0) remaining = fill(data, offset + before, remaining, isPadding)
            return remaining
        }
        if (count + size >= LIMIT) {
            val before = LIMIT - count
            append(data, offset, before)
            remaining -= before
            append(END_CODE, 0, END_CODE.size)
            if (isPadding) remaining -= END_CODE.size
            return remaining
        }
        append(data, offset, size)
        return 0
    }

    private fun flush() {
        if (count == 0) return
        val burst = spare.removeLastOrNull() ?: ShortArray(MAT_SIZE / 2)
        burst[0] = 0xF872.toShort()
        burst[1] = 0x4E1F
        burst[2] = TYPE_TRUEHD
        burst[3] = PAYLOAD_LENGTH.toShort()
        for (i in BURST_HEADER / 2 until MAT_SIZE / 2) burst[i] = word(mat, i * 2).toShort()
        full.addLast(burst)
        count = 0
    }

    private class MajorSync(val rateBits: Int, val outputTiming: Int)

    /** The rate, and the output timing where a restart header gives it, else -1. */
    private fun parseMajorSync(unit: ByteArray, size: Int): MajorSync? {
        if (size < 32) return null
        var headerSize = 28
        if (unit[29].toInt() and 1 != 0) headerSize += 2 + (unit[30].toInt() and 0xFF shr 4) * 2
        if (headerSize > size) return null

        var bit = 32
        fun read(bits: Int): Int {
            var value = 0
            repeat(bits) {
                val at = bit ushr 3
                val next = if (at < size) unit[at].toInt() ushr (7 - (bit and 7)) and 1 else 0
                value = value shl 1 or next
                bit++
            }
            return value
        }
        fun skip(bits: Int) {
            bit += bits
        }

        skip(32)
        val rate = read(4)
        skip(1 + 1 + 2 + 2 + 2 + 5 + 2 + 13 + 16 + 16 + 16 + 1 + 15)
        val substreams = read(4)
        skip(4 + (headerSize - 17) * 8)
        repeat(substreams) {
            val extra = read(1)
            skip(15)
            if (extra != 0) skip(16)
        }
        var timing = -1
        if (substreams > 0 && read(1) != 0 && read(1) != 0) {
            skip(14)
            timing = read(16)
        }
        return MajorSync(rate, timing)
    }

    private fun word(bytes: ByteArray, at: Int) =
        (bytes[at].toInt() and 0xFF shl 8) or (bytes[at + 1].toInt() and 0xFF)

    private companion object {
        const val MAT_SIZE = 61440
        const val BURST_HEADER = 8
        const val TYPE_TRUEHD: Short = 0x16
        const val PAYLOAD_LENGTH = 61424
        const val SPARE = 4

        val START_CODE = bytes(
            0x07, 0x9E, 0x00, 0x03, 0x84, 0x01, 0x01, 0x01, 0x80, 0x00,
            0x56, 0xA5, 0x3B, 0xF4, 0x81, 0x83, 0x49, 0x80, 0x77, 0xE0,
        )
        val MIDDLE_CODE = bytes(0xC3, 0xC1, 0x42, 0x49, 0x3B, 0xFA, 0x82, 0x83, 0x49, 0x80, 0x77, 0xE0)
        val END_CODE = bytes(
            0xC3, 0xC2, 0xC0, 0xC4, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0x97, 0x11, 0, 0, 0, 0, 0, 0, 0, 0,
        )
        val LIMIT = MAT_SIZE - END_CODE.size
        const val MIDDLE = 30708 + BURST_HEADER

        fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    }
}
