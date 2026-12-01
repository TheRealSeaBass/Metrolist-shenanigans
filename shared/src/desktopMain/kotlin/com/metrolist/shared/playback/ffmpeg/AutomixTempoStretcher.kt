package com.metrolist.shared.playback.ffmpeg

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Time-stretches 16-bit PCM by small tempo factors with WSOLA, keeping pitch.
 *
 * Unlike FFmpeg's atempo, the tempo can change at every hop without skipping audio, which AutoMix needs to glide a
 * song back to its own tempo after a beat-matched mix. Each emitted block is reported with the tempo it was stretched
 * at, so the renderer's position clock maps output frames to the song's own time exactly.
 */
internal class AutomixTempoStretcher(
    sampleRate: Int,
    private val channels: Int,
) {
    @Volatile
    var tempo = 1f

    private val frameSize = Integer.highestOneBit((sampleRate * 0.04).toInt().coerceAtLeast(64)) * 2
    private val hop = frameSize / 2
    private val tolerance = hop / 3
    private val window = FloatArray(frameSize) { (0.5 - 0.5 * cos(2.0 * PI * it / frameSize)).toFloat() }
    private var input = FloatArray(frameSize * channels * 4)
    private var mono = FloatArray(frameSize * 4)
    private var inputFrames = 0
    private var inputStart = 0L
    private var nominal = -hop.toDouble()
    private var previous = Long.MIN_VALUE
    private val overlap = FloatArray(hop * channels)
    private var aligned = false

    /** True once the tempo is back at 1 and the output has become an exact copy of the input. */
    val isIdentity: Boolean get() = tempo == 1f && aligned

    fun process(
        data: ByteArray,
        write: (ByteArray, Float) -> Unit,
    ) {
        append(data)
        while (true) {
            val stepTempo = tempo
            val next = if (previous == Long.MIN_VALUE) nominal.roundToLong() else (nominal + hop * stepTempo).roundToLong()
            if (next + tolerance + frameSize > inputStart + inputFrames) return
            if (previous == Long.MIN_VALUE) {
                previous = next
                for (index in 0 until hop * channels) {
                    overlap[index] =
                        window[hop + index / channels] * sample(next + hop + index / channels, index % channels)
                }
                continue
            }
            nominal += hop * stepTempo
            val chosen = bestMatch(next, previous + hop)
            aligned = stepTempo == 1f && chosen == previous + hop
            val out = ByteArray(hop * channels * 2)
            for (frame in 0 until hop) {
                for (channel in 0 until channels) {
                    val index = frame * channels + channel
                    val value = overlap[index] + window[frame] * sample(chosen + frame, channel)
                    overlap[index] = window[hop + frame] * sample(chosen + hop + frame, channel)
                    val pcm = value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    out[index * 2] = pcm.toByte()
                    out[index * 2 + 1] = (pcm shr 8).toByte()
                }
            }
            previous = chosen
            discardBefore(minOf(previous, nominal.toLong()) - tolerance)
            write(out, stepTempo)
        }
    }

    /**
     * Ends stretching: emits the rest of the buffered input unchanged. Only seamless once [isIdentity], because then
     * the pending overlap plus the unwindowed input reproduce the input exactly. The block's reported tempo absorbs
     * how far the chosen frames ran from the nominal ones, so the position clock is exact again afterwards.
     */
    fun finish(write: (ByteArray, Float) -> Unit) {
        if (previous == Long.MIN_VALUE) {
            if (inputFrames > 0) write(toPcm(inputStart, inputFrames), 1f)
            clear()
            return
        }
        val from = previous + hop
        val frames = (inputStart + inputFrames - from).coerceAtLeast(0L).toInt()
        if (frames > 0) {
            val drift = previous - nominal
            write(toPcm(from, frames), ((frames + drift) / frames).toFloat().coerceIn(0.5f, 2f))
        }
        clear()
    }

    fun clear() {
        inputFrames = 0
        inputStart = 0L
        nominal = -hop.toDouble()
        previous = Long.MIN_VALUE
        overlap.fill(0f)
        aligned = false
    }

    private fun bestMatch(
        nominalStart: Long,
        continuation: Long,
    ): Long {
        val low = (nominalStart - tolerance).coerceAtLeast(inputStart)
        val high = nominalStart + tolerance
        // A natural continuation reproduces the input exactly, so it wins ties and keeps tempo 1 lossless.
        var best = continuation.takeIf { it in low..high }
        var bestScore = best?.let { similarity(it, continuation, 1) } ?: Double.NEGATIVE_INFINITY
        var coarseBest = low
        var coarseScore = Double.NEGATIVE_INFINITY
        var candidate = low
        while (candidate <= high) {
            val score = similarity(candidate, continuation, COARSE_STRIDE)
            if (score > coarseScore) {
                coarseScore = score
                coarseBest = candidate
            }
            candidate += COARSE_STEP
        }
        for (fine in (coarseBest - COARSE_STEP + 1).coerceAtLeast(low)..(coarseBest + COARSE_STEP - 1).coerceAtMost(high)) {
            val score = similarity(fine, continuation, 1)
            if (score > bestScore + 1e-9) {
                bestScore = score
                best = fine
            }
        }
        return best ?: coarseBest
    }

    private fun similarity(
        candidate: Long,
        target: Long,
        stride: Int,
    ): Double {
        val a = (candidate - inputStart).toInt()
        val b = (target - inputStart).toInt()
        val length = minOf(hop, inputFrames - a, inputFrames - b)
        if (a < 0 || b < 0 || length <= 0) return 0.0
        var cross = 0.0
        var energy = 0.0
        var frame = 0
        while (frame < length) {
            val x = mono[a + frame]
            cross += x * mono[b + frame]
            energy += x * x
            frame += stride
        }
        return if (energy <= 0.0) 0.0 else cross / sqrt(energy)
    }

    private fun sample(
        frame: Long,
        channel: Int,
    ): Float {
        val index = frame - inputStart
        if (index < 0 || index >= inputFrames) return 0f
        return input[index.toInt() * channels + channel]
    }

    private fun append(data: ByteArray) {
        val frames = data.size / (2 * channels)
        if (frames == 0) return
        if ((inputFrames + frames) * channels > input.size) {
            input = input.copyOf(maxOf(input.size * 2, (inputFrames + frames) * channels))
            mono = mono.copyOf(input.size / channels)
        }
        var offset = inputFrames * channels
        var byte = 0
        for (frame in inputFrames until inputFrames + frames) {
            var sum = 0f
            repeat(channels) {
                val value = ((data[byte].toInt() and 0xFF) or (data[byte + 1].toInt() shl 8)).toShort().toFloat()
                input[offset++] = value
                sum += value
                byte += 2
            }
            mono[frame] = sum
        }
        inputFrames += frames
    }

    private fun discardBefore(frame: Long) {
        val drop = (frame - inputStart).coerceIn(0L, inputFrames.toLong()).toInt()
        if (drop == 0) return
        System.arraycopy(input, drop * channels, input, 0, (inputFrames - drop) * channels)
        System.arraycopy(mono, drop, mono, 0, inputFrames - drop)
        inputFrames -= drop
        inputStart += drop
    }

    private fun toPcm(
        from: Long,
        frames: Int,
    ): ByteArray {
        val out = ByteArray(frames * channels * 2)
        for (frame in 0 until frames) {
            for (channel in 0 until channels) {
                val pcm = sample(from + frame, channel).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val index = (frame * channels + channel) * 2
                out[index] = pcm.toByte()
                out[index + 1] = (pcm shr 8).toByte()
            }
        }
        return out
    }
}

private const val COARSE_STEP = 4
private const val COARSE_STRIDE = 4
