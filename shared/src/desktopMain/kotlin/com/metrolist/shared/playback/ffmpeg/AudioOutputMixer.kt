package com.metrolist.shared.playback.ffmpeg

import com.metrolist.shared.playback.AutomixLowCutFilter
import com.metrolist.shared.playback.automixLowCutHz
import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.FloatControl
import javax.sound.sampled.LineUnavailableException
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/** A line written to the shared output, which can be held back to a given output frame and faded sample by sample. */
internal interface MixedLine {
    /** Output frame at which this line's frame [lineFrame] is, or will be, mixed while it keeps playing. */
    fun mixerFrameOf(lineFrame: Long): Long

    /** Keeps this line silent until the output reaches [mixerFrame]; null mixes it as soon as it has audio. */
    fun holdUntil(mixerFrame: Long?)

    fun setFade(fade: MixerFade?)

    /** Runs the current fade to its end within [withinMs] from where it is now, and stops holding this line back. */
    fun finishFade(withinMs: Long)
}

/**
 * An equal-power AutoMix fade in or out over [frames] output frames starting at output frame [startFrame], during
 * which the bass passes from the line fading out to the one fading in.
 */
internal data class MixerFade(
    val startFrame: Long,
    val frames: Long,
    val fadeIn: Boolean,
    /** How far the fade is at [startFrame]; above 0 when a fade under way is sped up. */
    val fromProgress: Float = 0f,
) {
    fun progress(frame: Long): Float {
        val part = if (frames <= 0L) 1f else ((frame - startFrame).toFloat() / frames).coerceIn(0f, 1f)
        return fromProgress + (1f - fromProgress) * part
    }

    fun gain(frame: Long): Float = gainAt(progress(frame))

    fun gainAt(progress: Float): Float {
        val angle = progress * PI.toFloat() / 2f
        return if (fadeIn) sin(angle) else cos(angle)
    }

    /** This fade, run from where it is at output frame [frame] to its end over [frames]. */
    fun finishing(
        frame: Long,
        frames: Long,
    ): MixerFade = MixerFade(frame, frames, fadeIn, progress(frame))
}

class AudioOutputMixer internal constructor(
    private val openOutput: (AudioFormat, Int, String?) -> AudioSink,
    val channels: Int = 2,
    private val idleCloseNanos: Long = TimeUnit.SECONDS.toNanos(60),
) {
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private val voices = ArrayList<Voice>()
    private val chunks = ArrayDeque<Chunk>()
    private val frameSize = channels * 2
    private var format: AudioFormat? = null
    private var sampleRate = 0
    private var lineBufferFrames = 0
    private var maxChunkFrames = 0
    private var minChunkFrames = 0
    private var line: AudioSink? = null
    private var lineStarted = false
    private var preferredDevice: String? = null
    private var writtenFrames = 0L
    private var lineOpens = 0
    private var mixerThread: Thread? = null
    private var idleSinceNanos = 0L
    private var fullSinceNanos = 0L
    private var audioEndFrame = 0L
    private var mixBuffer = FloatArray(0)
    private var outputBuffer = ByteArray(0)
    private var released = false

    val outputLinesOpened: Int get() = lock.withLock { lineOpens }

    val outputFormat: AudioFormat? get() = lock.withLock { format }

    fun outputSampleRate(nativeRate: Int): Int =
        lock.withLock {
            if (sampleRate <= 0 && nativeRate > 0) adoptLocked(nativeRate)
            sampleRate.takeIf { it > 0 } ?: nativeRate
        }

    /**
     * Opens a voice of the shared output on [device], or the system default when null. Moving the output to another
     * device makes the open voices reopen there, replaying what they had not played yet.
     */
    internal fun openVoice(
        requested: AudioFormat,
        bufferSize: Int,
        device: String?,
    ): AudioSink =
        lock.withLock {
            check(!released) { "Audio output was released" }
            if (device != preferredDevice) {
                preferredDevice = device
                if (line is PipeWireAudioSink) dropLineLocked()
            }
            if (line == null && voices.isEmpty() && isMixable(requested)) adoptLocked(requested.sampleRate.roundToInt())
            val current = format
            if (current == null || !requested.matches(current)) return@withLock null
            ensureLineLocked(current)
            Voice(bufferSize / frameSize * frameSize + lineBufferFrames * frameSize).also {
                voices += it
                ensureMixerThreadLocked()
            }
        } ?: openOutput(requested, bufferSize, device)

    fun release() {
        lock.withLock {
            released = true
            voices.forEach { it.lose() }
            voices.clear()
            closeLineLocked()
            wake.signalAll()
        }
    }

    private fun isMixable(requested: AudioFormat): Boolean =
        requested.encoding == AudioFormat.Encoding.PCM_SIGNED &&
            requested.sampleSizeInBits == 16 &&
            requested.channels == channels &&
            !requested.isBigEndian &&
            requested.sampleRate > 0f

    private fun adoptLocked(rate: Int) {
        if (rate == sampleRate) return
        sampleRate = rate
        format = AudioFormat(rate.toFloat(), 16, channels, true, false)
        lineBufferFrames = rate / 10
        maxChunkFrames = rate / 50
        minChunkFrames = rate / 200
        mixBuffer = FloatArray(maxChunkFrames * channels)
        outputBuffer = ByteArray(maxChunkFrames * frameSize)
    }

    private fun ensureLineLocked(current: AudioFormat) {
        if (line != null) return
        val opened = openOutput(current, lineBufferFrames * frameSize, preferredDevice)
        line = opened
        lineStarted = false
        lineOpens++
        writtenFrames = runCatching { opened.longFramePosition }.getOrDefault(0L)
        audioEndFrame = writtenFrames
        chunks.clear()
        PlaybackEventLog.info(
            PlaybackEventKind.PLAYER,
            "Opened shared audio output.",
            details =
                mapOf(
                    "sampleRate" to sampleRate.toString(),
                    "channels" to channels.toString(),
                    "bufferMs" to (lineBufferFrames * 1_000L / sampleRate).toString(),
                ),
        )
    }

    private fun ensureMixerThreadLocked() {
        if (mixerThread?.isAlive == true) return
        mixerThread =
            Thread(::mixLoop, "AudioOutputMixer").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
                start()
            }
    }

    private fun mixLoop() {
        var running = true
        while (running) running = lock.withLock { mixOnceLocked() }
    }

    private fun mixOnceLocked(): Boolean {
        val output = line
        if (released || output == null) {
            mixerThread = null
            return false
        }
        var bufferedFrames = 0
        var silenceUntilHold = 0
        for (voice in voices) {
            if (!voice.started || voice.bufferedFrames == 0) continue
            val hold = voice.heldUntil
            if (hold == null || hold <= writtenFrames) {
                bufferedFrames = maxOf(bufferedFrames, voice.bufferedFrames)
            } else {
                silenceUntilHold = maxOf(silenceUntilHold, (hold - writtenFrames).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
        }
        // A held voice still needs the output to advance to its start when nothing else is playing.
        if (bufferedFrames == 0) bufferedFrames = silenceUntilHold
        // PipeWire takes only whole periods from a stream that is not draining, and the shared stream never drains,
        // so silence pushes out the end of the last song mixed.
        if (bufferedFrames == 0 && lineStarted && output is PipeWireAudioSink && (headFrameLocked() ?: audioEndFrame) < audioEndFrame) {
            bufferedFrames = minChunkFrames
        }
        if (bufferedFrames == 0) {
            fullSinceNanos = 0L
            if (voices.isNotEmpty()) {
                wake.await()
                return true
            }
            val idleNanos = System.nanoTime() - idleSinceNanos
            if (idleNanos < idleCloseNanos) {
                wake.awaitNanos(idleCloseNanos - idleNanos)
                return true
            }
            closeLineLocked()
            sampleRate = 0
            format = null
            mixerThread = null
            return false
        }
        val space =
            try {
                if (!output.isOpen) throw LineUnavailableException()
                output.available() / frameSize
            } catch (error: Exception) {
                loseLineLocked(error)
                return true
            }
        val wanted = minOf(bufferedFrames, maxChunkFrames)
        val minimum = minOf(wanted, minChunkFrames)
        if (space < minimum) {
            val now = System.nanoTime()
            if (fullSinceNanos == 0L || !lineStarted) {
                fullSinceNanos = now
            } else if (output is PipeWireAudioSink && now - fullSinceNanos >= OUTPUT_STALL_NANOS) {
                loseLineLocked(LineUnavailableException("PipeWire stopped consuming audio"))
                return true
            }
            wake.await(((minimum - space) * 1_000L / sampleRate).coerceIn(1L, 10L), TimeUnit.MILLISECONDS)
            return true
        }
        fullSinceNanos = 0L
        val frames = minOf(space, wanted)
        mixBuffer.fill(0f, 0, frames * channels)
        val contributors = ArrayList<Voice>(2)
        for (voice in voices) {
            if (voice.started && voice.bufferedFrames > 0) {
                val offset = ((voice.heldUntil ?: writtenFrames) - writtenFrames).coerceIn(0L, frames.toLong()).toInt()
                if (offset >= frames) continue
                voice.mixInto(mixBuffer, offset, minOf(frames - offset, voice.bufferedFrames), writtenFrames + offset)
                contributors += voice
            }
        }
        val limit = contributors.size > 1
        var byteIndex = 0
        for (index in 0 until frames * channels) {
            val sample = if (limit) limitSample(mixBuffer[index]) else mixBuffer[index].roundToInt().coerceIn(-32_768, 32_767)
            outputBuffer[byteIndex++] = sample.toByte()
            outputBuffer[byteIndex++] = (sample shr 8).toByte()
        }
        try {
            output.write(outputBuffer, 0, frames * frameSize)
            if (!lineStarted) {
                output.start()
                lineStarted = true
            }
        } catch (error: Exception) {
            loseLineLocked(error)
            return true
        }
        chunks.addLast(
            Chunk(
                writtenFrames,
                Array(contributors.size) { contributors[it] },
                IntArray(contributors.size) { contributors[it].lastMixedOffset },
                IntArray(contributors.size) { contributors[it].lastMixedFrames },
            ),
        )
        writtenFrames += frames
        if (contributors.isNotEmpty()) audioEndFrame = writtenFrames
        pruneChunksLocked()
        wake.signalAll()
        return true
    }

    private fun limitSample(sample: Float): Int {
        val magnitude = abs(sample)
        if (magnitude <= LIMITER_KNEE) return sample.roundToInt()
        val limited = LIMITER_KNEE + LIMITER_RANGE * tanh((magnitude - LIMITER_KNEE) / LIMITER_RANGE)
        return (if (sample < 0f) -limited else limited).roundToInt().coerceIn(-32_768, 32_767)
    }

    private fun headFrameLocked(): Long? = line?.let { runCatching { it.longFramePosition }.getOrNull() }

    private fun pruneChunksLocked(head: Long? = headFrameLocked()) {
        if (head == null) return
        while (chunks.isNotEmpty() && chunks.first().lastFrame <= head) chunks.removeFirst()
    }

    private fun inFlightFramesLocked(voice: Voice): Long {
        val head = headFrameLocked() ?: return 0L
        pruneChunksLocked(head)
        var total = 0L
        for (chunk in chunks) {
            val (offset, frames) = chunk.framesOf(voice)
            val start = chunk.start + offset
            val end = start + frames
            if (end > head) total += end - maxOf(head, start)
        }
        return total
    }

    private fun forgetInFlightLocked(voice: Voice) {
        for (chunk in chunks) chunk.forget(voice)
    }

    private fun stopLineIfIdleLocked() {
        if (voices.any { it.started }) return
        val output = line ?: return
        if (lineStarted) {
            runCatching { output.stop() }
            lineStarted = false
        }
    }

    private fun startLineLocked() {
        val output = line ?: return
        if (!lineStarted && chunks.isNotEmpty()) {
            runCatching { output.start() }
            lineStarted = true
            fullSinceNanos = 0L
        }
    }

    private fun flushLineLocked() {
        val output = line ?: return
        chunks.clear()
        runCatching { output.flush() }
        writtenFrames = runCatching { output.longFramePosition }.getOrDefault(writtenFrames)
        audioEndFrame = writtenFrames
    }

    private fun closeLineLocked() {
        val output = line ?: return
        line = null
        lineStarted = false
        fullSinceNanos = 0L
        chunks.clear()
        runCatching {
            output.flush()
            output.stop()
        }
        // A PipeWire stream keeps its own thread until it is closed, so close it even when stopping it failed.
        runCatching { output.close() }
    }

    private fun loseLineLocked(error: Exception) {
        PlaybackEventLog.warn(
            PlaybackEventKind.PLAYER,
            "Shared audio output failed; voices will reopen it.",
            details = mapOf("failureType" to (error::class.simpleName ?: "unknown")),
        )
        (line as? PipeWireAudioSink)?.let { LinuxAudioOutput.fallBack(it.failure ?: error) }
        dropLineLocked()
    }

    private fun dropLineLocked() {
        voices.forEach { it.lose() }
        voices.clear()
        closeLineLocked()
        wake.signalAll()
    }

    private class Chunk(
        val start: Long,
        private val voices: Array<Voice?>,
        private val offsets: IntArray,
        private val frames: IntArray,
    ) {
        val lastFrame: Long = start + (frames.indices.maxOfOrNull { offsets[it] + frames[it] } ?: 0)

        fun framesOf(voice: Voice): Pair<Int, Int> {
            for (index in voices.indices) {
                if (voices[index] === voice) return offsets[index] to frames[index]
            }
            return 0 to 0
        }

        fun forget(voice: Voice) {
            for (index in voices.indices) {
                if (voices[index] === voice) {
                    voices[index] = null
                    frames[index] = 0
                }
            }
        }
    }

    private inner class GainControl(
        private val voice: Voice,
    ) : FloatControl(Type.MASTER_GAIN, MIN_GAIN_DB, 0f, 0.01f, -1, 0f, "dB") {
        override fun setValue(newValue: Float) {
            super.setValue(newValue)
            val gain = if (newValue <= MIN_GAIN_DB) 0f else 10f.pow(newValue / 20f)
            lock.withLock { voice.targetGain = gain }
        }
    }

    private inner class Voice(
        private val capacity: Int,
    ) : AudioSink,
        MixedLine {
        private val ring = ByteArray(capacity)
        private val gainControl = GainControl(this)
        private var readIndex = 0
        private var writeIndex = 0
        private var bufferedBytes = 0
        private var consumedFrames = 0L
        private var appliedGain = 1f
        private var open = true
        var started = false
        var targetGain = 1f
        var lastMixedOffset = 0
        var lastMixedFrames = 0
        var heldUntil: Long? = null
        private var fade: MixerFade? = null
        private var lowCut: AutomixLowCutFilter? = null

        val bufferedFrames: Int get() = bufferedBytes / frameSize

        fun lose() {
            open = false
            started = false
            clearLocked()
        }

        private fun clearLocked() {
            bufferedBytes = 0
            readIndex = 0
            writeIndex = 0
        }

        fun mixInto(
            target: FloatArray,
            offset: Int,
            frames: Int,
            firstMixerFrame: Long,
        ) {
            val from = appliedGain
            val to = targetGain
            val fade = fade
            val filter =
                fade?.let {
                    lowCut?.takeIf { it.sampleRate == sampleRate } ?: AutomixLowCutFilter(sampleRate, channels).also { lowCut = it }
                }
            var index = offset * channels
            for (frame in 0 until frames) {
                val ramp = if (from == to) to else from + (to - from) * (frame + 1) / frames
                var gain = ramp
                if (fade != null) {
                    val progress = fade.progress(firstMixerFrame + frame)
                    if (frame % LOW_CUT_UPDATE_FRAMES == 0) filter?.setCutoff(automixLowCutHz(progress, fade.fadeIn))
                    gain = ramp * fade.gainAt(progress)
                }
                for (channel in 0 until channels) {
                    val low = ring[readIndex].toInt() and 0xFF
                    val high = ring[readIndex + 1].toInt()
                    val raw = ((high shl 8) or low).toFloat()
                    val sample = filter?.process(raw, channel) ?: raw
                    target[index++] += if (gain == 1f) sample else sample * gain
                    readIndex += 2
                    if (readIndex == capacity) readIndex = 0
                }
            }
            appliedGain = to
            bufferedBytes -= frames * frameSize
            consumedFrames += frames
            lastMixedOffset = offset
            lastMixedFrames = frames
        }

        override fun mixerFrameOf(lineFrame: Long): Long = lock.withLock { writtenFrames + lineFrame - consumedFrames }

        override fun holdUntil(mixerFrame: Long?) {
            lock.withLock {
                heldUntil = mixerFrame
                wake.signalAll()
            }
        }

        override fun setFade(fade: MixerFade?) {
            lock.withLock {
                this.fade = fade
                if (fade == null) lowCut?.setCutoff(0f)
            }
        }

        override fun finishFade(withinMs: Long) {
            lock.withLock {
                fade = fade?.finishing(writtenFrames, withinMs * sampleRate / 1_000L)
                heldUntil = null
                wake.signalAll()
            }
        }

        private fun freeBytesLocked(): Int = (capacity - bufferedBytes - inFlightFramesLocked(this).toInt() * frameSize).coerceAtLeast(0)

        override fun write(
            data: ByteArray,
            offset: Int,
            length: Int,
        ): Int =
            lock.withLock {
                if (!open) return@withLock 0
                val count = minOf(length, freeBytesLocked()) / frameSize * frameSize
                var copied = 0
                while (copied < count) {
                    val run = minOf(count - copied, capacity - writeIndex)
                    System.arraycopy(data, offset + copied, ring, writeIndex, run)
                    writeIndex = (writeIndex + run) % capacity
                    copied += run
                }
                bufferedBytes += count
                if (count > 0) wake.signalAll()
                count
            }

        override fun available(): Int = lock.withLock { if (open) freeBytesLocked() else 0 }

        override val bufferSize get() = capacity

        override val masterGainControl: FloatControl get() = gainControl

        override fun start() {
            lock.withLock {
                if (!open || started) return@withLock
                started = true
                startLineLocked()
                wake.signalAll()
            }
        }

        override fun stop() {
            lock.withLock {
                if (!started) return@withLock
                started = false
                stopLineIfIdleLocked()
            }
        }

        override fun flush() {
            lock.withLock {
                clearLocked()
                if (voices.any { it !== this && inFlightFramesLocked(it) > 0L }) {
                    forgetInFlightLocked(this)
                } else {
                    flushLineLocked()
                }
            }
        }

        override fun close() {
            lock.withLock {
                val wasOpen = open
                open = false
                started = false
                clearLocked()
                if (!voices.remove(this) || !wasOpen) return@withLock
                if (voices.isEmpty()) {
                    flushLineLocked()
                    stopLineIfIdleLocked()
                    idleSinceNanos = System.nanoTime()
                } else {
                    forgetInFlightLocked(this)
                    stopLineIfIdleLocked()
                }
                wake.signalAll()
            }
        }

        override val isOpen get() = lock.withLock { open }

        override val isActive get() = lock.withLock { open && started }

        override val isRunning get() = isActive

        override val longFramePosition get() = lock.withLock { (consumedFrames - inFlightFramesLocked(this)).coerceAtLeast(0L) }
    }

    companion object {
        private const val MIN_GAIN_DB = -80f
        private val OUTPUT_STALL_NANOS = TimeUnit.SECONDS.toNanos(5)
        private const val LOW_CUT_UPDATE_FRAMES = 32
        private const val FULL_SCALE = 32_767f
        private const val LIMITER_KNEE = FULL_SCALE * 0.89f
        private const val LIMITER_RANGE = FULL_SCALE - LIMITER_KNEE

        val shared: AudioOutputMixer by lazy { AudioOutputMixer(LinuxAudioOutput::open) }
    }
}
