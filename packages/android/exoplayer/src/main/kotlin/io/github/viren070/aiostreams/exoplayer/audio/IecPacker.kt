package io.github.viren070.aiostreams.exoplayer.audio

import java.nio.ByteBuffer

/** Packs one format's frames into IEC 61937 bursts, as the 16-bit words of an 8-channel track. */
internal interface IecPacker {
    /** Samples in one unit, known once one has been packed. */
    val samplesPerUnit: Int

    /** The size of the unit at the buffer's position, or 0 where there's no whole one. */
    fun unitSize(buffer: ByteBuffer): Int

    /** Takes the unit of [size] bytes. False for one dropped. */
    fun pack(unit: ByteArray, size: Int): Boolean

    /** The next finished burst, to hand back through [recycle]. */
    fun poll(): ShortArray?

    fun recycle(burst: ShortArray)

    /** Queues anything part-filled at the end of a stream. */
    fun finish()

    fun reset()
}
