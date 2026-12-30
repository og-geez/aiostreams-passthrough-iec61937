package io.github.viren070.aiostreams.exoplayer.audio

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput as MediaAudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DtsUtil
import io.github.viren070.aiostreams.logs.AppLog
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Passes Dolby Digital, TrueHD, DTS and DTS-HD through as IEC 61937, packed here, as Kodi's
 * "AudioTrack (IEC)" does, for devices whose own output of them doesn't work. Dolby Digital
 * Plus keeps the device's own. The sink still sees the format's
 * own output: it hands over raw frames and counts time at the sound's own rate.
 */
@OptIn(UnstableApi::class)
internal class IecOutput private constructor(
    private val track: AudioTrack,
    private val config: OutputConfig,
    private val trackRate: Int,
    private val channels: Int,
    private val packer: IecPacker,
) : MediaAudioOutput {
    private val listeners = CopyOnWriteArraySet<MediaAudioOutput.Listener>()
    private var unit = ByteArray(8192)
    private val timestamp = AudioTimestamp()

    /** The burst going to the track, and how many of its words have gone. */
    private var burst: ShortArray? = null
    private var burstSent = 0

    private var wordsWritten = 0L

    /** The frames the sink counts for one of its buffers, and in all. */
    private var framesPerBuffer = 0
    private var sinkFrames = 0L

    /** Units dropped ahead of the first packed, such as TrueHD before a major sync, which the sink has counted. */
    private var skippedUnits = 0
    private var packedAny = false
    private var skippedUs = 0L

    private var headRaw = 0L
    private var headWraps = 0L
    private var lastFrames = 0L
    private var stopped = false
    private var stopFrames = 0L
    private var stopAtMs = 0L
    private var advancing = false

    override fun play() {
        if (!stopped) track.play()
    }

    override fun pause() {
        if (!stopped) track.pause()
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        if (framesPerBuffer == 0) framesPerBuffer = framesIn(buffer)
        if (!drain()) return false
        while (buffer.hasRemaining()) {
            val size = packer.unitSize(buffer)
            if (size == 0) break
            if (size > unit.size) unit = ByteArray(size)
            buffer.get(unit, 0, size)
            if (packer.pack(unit, size)) {
                if (!packedAny) {
                    packedAny = true
                    skippedUs = skippedUnits.toLong() * packer.samplesPerUnit * C.MICROS_PER_SECOND / config.sampleRate
                }
            } else if (!packedAny) {
                skippedUnits++
            }
            if (!drain() && buffer.hasRemaining()) return false
        }
        // What's left isn't a whole unit.
        buffer.position(buffer.limit())
        sinkFrames += framesPerBuffer.toLong() * encodedAccessUnitCount
        return true
    }

    /** The frames the sink counts for this buffer, worked out as the sink does. 0 if it can't be told. */
    private fun framesIn(buffer: ByteBuffer): Int {
        if (config.encoding == C.ENCODING_AC3) return packer.samplesPerUnit
        if (config.encoding != C.ENCODING_DOLBY_TRUEHD) return DtsUtil.parseDtsAudioSampleCount(buffer)
        val sync = Ac3Util.findTrueHdSyncframeOffset(buffer)
        if (sync == C.INDEX_UNSET) return 0
        return Ac3Util.parseTrueHdSyncframeAudioSampleCount(buffer, sync) * Ac3Util.TRUEHD_RECHUNK_SAMPLE_COUNT
    }

    /** Sends the finished bursts. False while the track is full. */
    private fun drain(blocking: Boolean = false): Boolean {
        while (true) {
            val next = burst ?: packer.poll()?.also {
                burst = it
                burstSent = 0
            } ?: return true
            val mode = if (blocking) AudioTrack.WRITE_BLOCKING else AudioTrack.WRITE_NON_BLOCKING
            val sent = track.write(next, burstSent, next.size - burstSent, mode)
            if (sent < 0) {
                throw MediaAudioOutput.WriteException(sent, sent == AudioTrack.ERROR_DEAD_OBJECT)
            }
            burstSent += sent
            wordsWritten += sent
            if (burstSent < next.size) return false
            packer.recycle(next)
            burst = null
        }
    }

    override fun flush() {
        track.pause()
        track.flush()
        packer.reset()
        burst = null
        burstSent = 0
        wordsWritten = 0
        framesPerBuffer = 0
        sinkFrames = 0
        skippedUnits = 0
        packedAny = false
        skippedUs = 0
        headRaw = 0
        headWraps = 0
        lastFrames = 0
        stopped = false
        advancing = false
    }

    override fun stop() {
        if (stopped) return
        packer.finish()
        // A paused track takes no more, and a blocking write to it would never return.
        runCatching { drain(blocking = track.playState == AudioTrack.PLAYSTATE_PLAYING) }
            .onFailure { AppLog.i(TAG, "the last of the sound was lost: ${it.message}") }
        stopFrames = playedFrames()
        stopAtMs = SystemClock.elapsedRealtime()
        stopped = true
        track.stop()
    }

    override fun release() {
        track.pause()
        track.flush()
        track.release()
        listeners.forEach { it.onReleased() }
    }

    override fun getPositionUs(): Long {
        val frames = if (stopped) {
            // A stopped track's position can't be read, so time it out.
            val since = (SystemClock.elapsedRealtime() - stopAtMs) * trackRate / 1000
            if (stopFrames + since >= wordsWritten / channels) return sinkFrames * C.MICROS_PER_SECOND / config.sampleRate
            stopFrames + since
        } else {
            playedFrames()
        }
        lastFrames = max(lastFrames, frames)
        if (lastFrames == 0L) return 0
        if (!advancing) {
            advancing = true
            AppLog.i(TAG, "IEC 61937 output is playing")
            val start = System.currentTimeMillis() - lastFrames * 1000 / trackRate
            listeners.forEach { it.onPositionAdvancing(start) }
        }
        return lastFrames * C.MICROS_PER_SECOND / trackRate + skippedUs
    }

    /** The track's frames heard so far, from its timestamp where it gives a believable one. */
    private fun playedFrames(): Long {
        val raw = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (raw < headRaw) headWraps++
        headRaw = raw
        val head = (headWraps shl 32) + raw
        var frames = head
        if (track.playState == AudioTrack.PLAYSTATE_PLAYING && track.getTimestamp(timestamp) && timestamp.framePosition > 0) {
            val estimate = timestamp.framePosition + (System.nanoTime() - timestamp.nanoTime) * trackRate / 1_000_000_000L
            if (abs(estimate - head) < trackRate) frames = estimate
        }
        return min(frames, wordsWritten / channels)
    }

    override fun setVolume(volume: Float) {
        track.setVolume(volume)
    }

    override fun isOffloadedPlayback() = false

    override fun getAudioSessionId() = track.audioSessionId

    override fun getSampleRate() = config.sampleRate

    override fun getBufferSizeInFrames() = config.bufferSize.toLong()

    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT

    override fun isStalled() = false

    override fun addListener(listener: MediaAudioOutput.Listener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: MediaAudioOutput.Listener) {
        listeners.remove(listener)
    }

    // Encoded sound can't change speed; the sink decodes it instead.
    override fun setPlaybackParameters(playbackParams: PlaybackParameters) {}

    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) {}

    override fun setOffloadEndOfStream() {}

    override fun attachAuxEffect(effectId: Int) {}

    override fun setAuxEffectSendLevel(level: Float) {}

    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) {
        track.setPreferredDevice(preferredDevice)
    }

    /** The track an encoding goes out on, and what packs it. */
    private class Carrier(
        val name: String,
        val packer: IecPacker,
        val rate: Int,
        val channels: Int,
        /** The largest burst, or a likely one for DTS. */
        val burstBytes: Int,
    )

    companion object {
        private const val TAG = "audio"
        private const val BUFFERED_BURSTS = 8

        /**
         * Null for other formats, and where the device won't open an IEC 61937 track, to fall
         * back to its own output.
         */
        fun open(config: OutputConfig): IecOutput? {
            if (config.isTunneling || config.isOffload) return null
            val carrier = carrierFor(config) ?: return null
            val mask =
                if (carrier.channels == 8) AudioFormat.CHANNEL_OUT_7POINT1_SURROUND else AudioFormat.CHANNEL_OUT_STEREO
            var track: AudioTrack? = null
            return try {
                val minimum = AudioTrack.getMinBufferSize(carrier.rate, mask, AudioFormat.ENCODING_IEC61937)
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(config.audioAttributes.platformAudioAttributes)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_IEC61937)
                            .setSampleRate(carrier.rate)
                            .setChannelMask(mask)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(max(minimum, BUFFERED_BURSTS * carrier.burstBytes))
                if (config.audioSessionId != C.AUDIO_SESSION_ID_UNSET) builder.setSessionId(config.audioSessionId)
                val opened = builder.build().also { track = it }
                check(opened.state == AudioTrack.STATE_INITIALIZED) { "not initialised" }
                // Start on two bursts rather than a full buffer.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    opened.setStartThresholdInFrames(2 * carrier.burstBytes / (carrier.channels * 2))
                }
                AppLog.i(TAG, "${carrier.name} goes out as IEC 61937, ${carrier.rate} Hz ${carrier.channels} ch")
                IecOutput(opened, config, carrier.rate, carrier.channels, carrier.packer)
            } catch (e: Exception) {
                track?.release()
                AppLog.i(TAG, "no IEC 61937 output for ${carrier.name}, using the device's own: ${e.message}")
                null
            }
        }

        private fun carrierFor(config: OutputConfig): Carrier? {
            val high = if (config.sampleRate % 44_100 == 0) 176_400 else 192_000
            // The sink counts DTS's frames right only up to 48 kHz; OutputSink sees to that.
            val dts = config.sampleRate <= 48_000
            return when (config.encoding) {
                C.ENCODING_DOLBY_TRUEHD -> Carrier("TrueHD", TrueHdMat(), high, 8, 61_440)
                C.ENCODING_DTS_HD -> if (dts) Carrier("DTS-HD", DtsHdBursts(high), high, 8, 61_440) else null
                C.ENCODING_AC3 -> Carrier("Dolby Digital", Ac3Bursts(), config.sampleRate, 2, 6144)
                C.ENCODING_DTS -> if (dts) Carrier("DTS", DtsBursts(), config.sampleRate, 2, 6144) else null
                else -> null
            }
        }
    }
}
