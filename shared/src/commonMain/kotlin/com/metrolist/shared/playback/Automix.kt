package com.metrolist.shared.playback

import com.metrolist.shared.settings.CrossfadeCurve
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.math.log10

const val AUTOMIX_SILENCE_PEAK = 64
const val AUTOMIX_MAX_LEADING_TRIM_MS = 8_000L
const val AUTOMIX_TAIL_SCAN_MS = 30_000L

private const val BLOCK_MS = 100L
private const val BLOCKS_PER_WINDOW = 10
private const val WINDOW_MS = BLOCK_MS * BLOCKS_PER_WINDOW
private const val ABSOLUTE_GATE_DB = -60f
private const val RELATIVE_GATE_DB = 10f
private const val HISTOGRAM_BINS = 60
private const val MIN_BODY_BLOCKS = 100
private const val SILENCE_DB = -55f
private const val FULL_SCALE_SQUARED = 32_768.0 * 32_768.0
private const val MIN_LOOKOUT_MS = 10_000L
private const val MAX_LOOKOUT_MS = 20_000L
private const val OUTRO_DROP_DB = 9f
private const val MIN_FADE_MS = 1_000L

enum class AutomixCue {
    OUTRO,
    END,
}

data class AutomixTransition(
    val fadeMs: Long,
    val cue: AutomixCue,
) {
    fun curve(selected: CrossfadeCurve): CrossfadeCurve = if (cue == AutomixCue.END) selected else CrossfadeCurve.EQUAL_POWER
}

class AutomixLevelMeter(
    sampleRate: Int,
    channels: Int,
) {
    private val lock = SynchronizedObject()
    private val blockSamples = (sampleRate.toLong() * channels * BLOCK_MS / 1_000L).toInt().coerceAtLeast(1)
    private val binEnergy = DoubleArray(HISTOGRAM_BINS)
    private val binBlocks = IntArray(HISTOGRAM_BINS)
    private var gatedBlocks = 0
    private var blockEnergy = 0.0
    private var blockFill = 0

    fun addPcm16(
        sumSquares: Double,
        samples: Int,
    ) {
        if (samples <= 0) return
        synchronized(lock) {
            val meanSquare = sumSquares / samples / FULL_SCALE_SQUARED
            var remaining = samples
            while (remaining > 0) {
                val taken = minOf(remaining, blockSamples - blockFill)
                blockEnergy += meanSquare * taken
                blockFill += taken
                remaining -= taken
                if (blockFill == blockSamples) closeBlockLocked()
            }
        }
    }

    fun bodyDb(): Float? =
        synchronized(lock) {
            if (gatedBlocks < MIN_BODY_BLOCKS) return null
            var energy = 0.0
            var blocks = 0
            for (bin in 0 until HISTOGRAM_BINS) {
                energy += binEnergy[bin]
                blocks += binBlocks[bin]
            }
            val gate = decibels(energy / blocks) - RELATIVE_GATE_DB
            energy = 0.0
            blocks = 0
            for (bin in 0 until HISTOGRAM_BINS) {
                if (ABSOLUTE_GATE_DB + bin + 1 <= gate) continue
                energy += binEnergy[bin]
                blocks += binBlocks[bin]
            }
            if (blocks == 0) null else decibels(energy / blocks)
        }

    private fun closeBlockLocked() {
        val meanSquare = blockEnergy / blockSamples
        blockEnergy = 0.0
        blockFill = 0
        val level = decibels(meanSquare)
        if (level >= ABSOLUTE_GATE_DB) {
            val bin = (level - ABSOLUTE_GATE_DB).toInt().coerceIn(0, HISTOGRAM_BINS - 1)
            binEnergy[bin] += meanSquare
            binBlocks[bin]++
            gatedBlocks++
        }
    }
}

data class AutomixTail(
    val startMs: Long,
    val loudEndMs: Long,
    val audibleEndMs: Long,
) {
    fun transitionAt(
        positionMs: Long,
        fadeMs: Long,
        speed: Float = 1f,
    ): AutomixTransition? {
        if (fadeMs <= 0L) return null
        val alignedMs = audibleEndMs - (fadeMs * speed).toLong()
        val earliestMs = audibleEndMs - (automixLookoutMs(fadeMs) * speed).toLong()
        val beginMs = maxOf(startMs, earliestMs, minOf(loudEndMs, alignedMs))
        if (positionMs < beginMs) return null
        val remainingMs = ((audibleEndMs - positionMs) / speed).toLong()
        val cue = if (alignedMs - beginMs >= WINDOW_MS) AutomixCue.OUTRO else AutomixCue.END
        return AutomixTransition(minOf(fadeMs, maxOf(remainingMs, MIN_FADE_MS)), cue)
    }
}

class AutomixTailMeter(
    sampleRate: Int,
    channels: Int,
    private val startMs: Long,
) {
    private val blockSamples = (sampleRate.toLong() * channels * BLOCK_MS / 1_000L).toInt().coerceAtLeast(1)
    private var blocks = DoubleArray(BLOCKS_PER_WINDOW * 32)
    private var blockCount = 0
    private var blockEnergy = 0.0
    private var blockFill = 0

    fun addPcm16(sample: Int) {
        blockEnergy += sample.toDouble() * sample
        if (++blockFill < blockSamples) return
        if (blockCount == blocks.size) blocks = blocks.copyOf(blocks.size * 2)
        blocks[blockCount++] = blockEnergy / blockSamples / FULL_SCALE_SQUARED
        blockEnergy = 0.0
        blockFill = 0
    }

    fun addPcm16(data: ByteArray) {
        var index = 0
        while (index + 1 < data.size) {
            addPcm16((data[index].toInt() and 0xFF) or (data[index + 1].toInt() shl 8))
            index += 2
        }
    }

    fun tail(bodyDb: Float?): AutomixTail? {
        if (blockCount < BLOCKS_PER_WINDOW) return null
        var lastAudible = blockCount - 1
        while (lastAudible >= 0 && decibels(blocks[lastAudible]) < SILENCE_DB) lastAudible--
        if (lastAudible < 0) return AutomixTail(startMs, startMs, startMs)
        val windows = FloatArray(blockCount - BLOCKS_PER_WINDOW + 1)
        var energy = 0.0
        for (index in 0 until blockCount) {
            energy += blocks[index]
            if (index >= BLOCKS_PER_WINDOW) energy -= blocks[index - BLOCKS_PER_WINDOW]
            if (index >= BLOCKS_PER_WINDOW - 1) windows[index - BLOCKS_PER_WINDOW + 1] = decibels(energy / BLOCKS_PER_WINDOW)
        }
        val reference = bodyDb ?: windows.max()
        val lastLoud = windows.indexOfLast { it >= reference - OUTRO_DROP_DB }
        val audibleEndMs = startMs + (lastAudible + 1) * BLOCK_MS
        val loudEndMs = if (lastLoud < 0) startMs else minOf(audibleEndMs, startMs + (lastLoud + BLOCKS_PER_WINDOW) * BLOCK_MS)
        return AutomixTail(startMs, loudEndMs, audibleEndMs)
    }
}

fun automixLookoutMs(fadeMs: Long): Long = (fadeMs * 2).coerceIn(MIN_LOOKOUT_MS, MAX_LOOKOUT_MS)

private fun decibels(meanSquare: Double): Float = if (meanSquare <= 1e-12) -120f else (10.0 * log10(meanSquare)).toFloat()
