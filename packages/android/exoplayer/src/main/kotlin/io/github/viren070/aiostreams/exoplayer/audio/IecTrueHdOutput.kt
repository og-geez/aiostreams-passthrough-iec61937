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
import io.github.viren070.aiostreams.logs.AppLog
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Passes TrueHD through as IEC 61937, packed here, as Kodi's "AudioTrack (IEC)" does, for
 * devices whose own TrueHD output doesn't work. The sink still sees a TrueHD output: it
 * hands over raw access units and counts time at the sound's own rate.
 */
@OptIn(UnstableApi::class)
internal class IecTrueHdOutput private constructor(
    private val track: AudioTrack,
    private val config: OutputConfig,
    private val trackRate: Int,
) : MediaAudioOutput {
    private val listeners = CopyOnWriteArraySet<MediaAudioOutput.Listener>()
    private val mat = TrueHdMat()
    private var unit = ByteArray(8192)
    private val timestamp = AudioTimestamp()

    /** The burst going to the track, and how many of its words have gone. */
    private var burst: ShortArray? = null
    private var burstSent = 0

    private var wordsWritten = 0L

    /** The frames the sink counts for one of its buffers, and in all. */
    private var framesPerBuffer = 0
    private var sinkFrames = 0L

    /** Access units dropped ahead of the first major sync, which the sink has counted. */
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
        if (framesPerBuffer == 0) {
            val sync = Ac3Util.findTrueHdSyncframeOffset(buffer)
            if (sync != C.INDEX_UNSET) {
                framesPerBuffer =
                    Ac3Util.parseTrueHdSyncframeAudioSampleCount(buffer, sync) * Ac3Util.TRUEHD_RECHUNK_SAMPLE_COUNT
            }
        }
        if (!drain()) return false
        while (buffer.remaining() >= 2) {
            val at = buffer.position()
            val size = ((buffer.get(at).toInt() and 0x0F shl 8) or (buffer.get(at + 1).toInt() and 0xFF)) * 2
            if (size < 10 || size > buffer.remaining()) break
            if (size > unit.size) unit = ByteArray(size)
            buffer.get(unit, 0, size)
            if (mat.pack(unit, size)) {
                if (!packedAny) {
                    packedAny = true
                    skippedUs = skippedUnits.toLong() * mat.samplesPerUnit * C.MICROS_PER_SECOND / config.sampleRate
                }
            } else if (!packedAny) {
                skippedUnits++
            }
            if (!drain() && buffer.hasRemaining()) return false
        }
        // What's left isn't a whole access unit.
        buffer.position(buffer.limit())
        sinkFrames += framesPerBuffer.toLong() * encodedAccessUnitCount
        return true
    }

    /** Sends the finished bursts. False while the track is full. */
    private fun drain(blocking: Boolean = false): Boolean {
        while (true) {
            val next = burst ?: mat.poll()?.also {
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
            mat.recycle(next)
            burst = null
        }
    }

    override fun flush() {
        track.pause()
        track.flush()
        mat.reset()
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
        mat.finish()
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
            if (stopFrames + since >= wordsWritten / CHANNELS) return sinkFrames * C.MICROS_PER_SECOND / config.sampleRate
            stopFrames + since
        } else {
            playedFrames()
        }
        lastFrames = max(lastFrames, frames)
        if (lastFrames == 0L) return 0
        if (!advancing) {
            advancing = true
            AppLog.i(TAG, "TrueHD IEC output is playing")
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
        return min(frames, wordsWritten / CHANNELS)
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

    companion object {
        private const val TAG = "audio"
        private const val CHANNELS = 8
        private const val BURST_BYTES = 61440

        /** 160 ms of sound. */
        private const val BUFFERED_BURSTS = 8

        /** Null where the device won't open an IEC 61937 track for it, to fall back to its own TrueHD output. */
        fun open(config: OutputConfig): IecTrueHdOutput? {
            if (config.encoding != C.ENCODING_DOLBY_TRUEHD || config.isTunneling || config.isOffload) return null
            val rate = if (config.sampleRate % 44_100 == 0) 176_400 else 192_000
            val mask = AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            var track: AudioTrack? = null
            return try {
                val minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_IEC61937)
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(config.audioAttributes.platformAudioAttributes)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_IEC61937)
                            .setSampleRate(rate)
                            .setChannelMask(mask)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(max(minimum, BUFFERED_BURSTS * BURST_BYTES))
                if (config.audioSessionId != C.AUDIO_SESSION_ID_UNSET) builder.setSessionId(config.audioSessionId)
                val opened = builder.build().also { track = it }
                check(opened.state == AudioTrack.STATE_INITIALIZED) { "not initialised" }
                // Start on two bursts rather than a full buffer.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    opened.setStartThresholdInFrames(2 * BURST_BYTES / (CHANNELS * 2))
                }
                AppLog.i(TAG, "TrueHD goes out as IEC 61937, $rate Hz $CHANNELS ch")
                IecTrueHdOutput(opened, config, rate)
            } catch (e: Exception) {
                track?.release()
                AppLog.i(TAG, "no IEC 61937 output for TrueHD, using the device's own: ${e.message}")
                null
            }
        }
    }
}
