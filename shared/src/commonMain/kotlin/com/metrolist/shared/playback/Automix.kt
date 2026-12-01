package com.metrolist.shared.playback

import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** How much of the end of the outgoing song AutoMix reads, enough for a 32-beat mix at slow tempos. */
const val AUTOMIX_TAIL_SCAN_MS = 30_000L

/** How much of the start of the incoming song AutoMix reads. */
const val AUTOMIX_HEAD_SCAN_MS = 20_000L

/** AutoMix reads nothing until the current song has played this long, so skipping through songs costs nothing. */
const val AUTOMIX_LISTEN_MS = 5_000L

/** AutoMix reads both songs once the current one is this close to its end, which leaves time to plan any mix. */
const val AUTOMIX_ANALYZE_BEFORE_END_MS = AUTOMIX_TAIL_SCAN_MS + 15_000L

/** The next song is opened this long before its mix starts rather than as soon as the mix is planned. */
const val AUTOMIX_PREPARE_LEAD_MS = 10_000L

/** The mix is handed to the output this long before it starts. From then on the incoming song stays next. */
const val AUTOMIX_COMMIT_LEAD_MS = 1_500L

/** After a beat-matched mix, the incoming song returns to its own tempo over this long. */
const val AUTOMIX_TEMPO_RECOVERY_MS = 8_000L

/** Seeking forward during a mix ends it this quickly, moving on to the song coming in. */
const val AUTOMIX_FINISH_MS = 400L

private const val BLOCK_MS = 100L
private const val ABSOLUTE_GATE_DB = -60f
private const val RELATIVE_GATE_DB = 10f
private const val HISTOGRAM_BINS = 60
private const val MIN_BODY_BLOCKS = 100
private const val SILENCE_DB = -55f
private const val LOUD_DROP_DB = 9f
private const val OUTRO_DROP_DB = 6f
private const val LOUD_WINDOW_BLOCKS = 10
private const val FULL_SCALE_SQUARED = 32_768.0 * 32_768.0
private const val FRAME_SIZE = 1_024
private const val HOP_SIZE = 512
private const val MAX_ONSET_HZ = 8_000
private const val KICK_MAX_HZ = 150
private const val KICK_WEIGHT = 3f
private const val MIN_BPM = 70.0
private const val MAX_BPM = 180.0
private const val TEMPO_PRIOR_BPM = 120.0
private const val MIN_GRID_SECONDS = 8.0
private const val MIN_ONSET_STRENGTH = 2f
private const val MIN_KICK_STRENGTH = 0.05f
private const val MIN_BEAT_CONFIDENCE = 0.2f
private const val MAX_STRETCH = 0.06
private const val MAX_MIX_MS = 20_000.0
private const val SHORT_MIX_BEATS = 8
private const val MIX_BEATS = 16
private const val LONG_MIX_BEATS = 32
private const val PHRASE_BEATS = 8
private const val MAX_CUT_BEATS = 16
private const val MIN_BLEND_MS = 4_000L
private const val MAX_BLEND_MS = 12_000L
private const val MAX_CUT_MS = 8_000L
private const val MIN_LATE_MIX_BEATS = 4
private const val MIN_LATE_BLEND_MS = 1_000L
private const val MAX_LISTEN_STEP_MS = 3_000L
private const val SEEK_LISTEN_MS = 1_000L
private const val CACHED_HEADS = 4
private const val LOW_CUT_HZ = 220f
private const val LOW_CUT_OFF_HZ = 20f
private const val INCOMING_BASS_FROM = 0.4f
private const val OUTGOING_BASS_FROM = 0.45f
private const val BASS_SWAP_SPAN = 0.15f
private const val PHASE_TOLERANCE_MS = 5.0
private const val PHASE_CORRECTION_MS = 1_000.0
private const val MAX_PHASE_NUDGE = 0.03

/** Measures a song's gated loudness while it plays, so AutoMix can tell its outro from its body. */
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

/**
 * What AutoMix keeps between plans: how long the current song has really played, and what was read of each song, so
 * a queue edit or a seek only reads the song it changes.
 */
class AutomixMemory {
    private val lock = SynchronizedObject()
    private var listenInstanceId = 0L
    private var listenPositionMs = 0L
    private var listenedMs = 0L
    private var sinceSeekMs: Long? = null
    private var tail: Pair<Long, AutomixSection?>? = null
    private val heads = LinkedHashMap<String, AutomixSection>()

    /** Counts playing time between position samples; seeks and pauses do not count. */
    fun trackListening(
        instanceId: Long,
        positionMs: Long,
        playing: Boolean,
    ) = synchronized(lock) {
        val stepMs = positionMs - listenPositionMs
        if (instanceId != listenInstanceId) {
            listenInstanceId = instanceId
            listenedMs = 0L
            sinceSeekMs = null
        } else if (playing && stepMs in 1L..MAX_LISTEN_STEP_MS) {
            listenedMs += stepMs
            sinceSeekMs = sinceSeekMs?.plus(stepMs)
        } else if (abs(stepMs) > MAX_LISTEN_STEP_MS) {
            sinceSeekMs = 0L
        }
        listenPositionMs = positionMs
    }

    /**
     * True once the song has played for a few seconds, or for one second after a seek: seeking within a song shows it
     * is being listened to rather than skipped, and a seek towards its end leaves little time to read it.
     */
    fun hasListened(instanceId: Long): Boolean =
        synchronized(lock) {
            listenInstanceId == instanceId && (listenedMs >= AUTOMIX_LISTEN_MS || (sinceSeekMs ?: 0L) >= SEEK_LISTEN_MS)
        }

    /** The end of the playing song, read with [read] once per playback. Blocks while reading. */
    fun tail(
        instanceId: Long,
        isActive: () -> Boolean,
        read: () -> AutomixSection?,
    ): AutomixSection? {
        synchronized(lock) { tail?.takeIf { it.first == instanceId }?.let { return it.second } }
        val section = read()
        if (isActive()) synchronized(lock) { tail = instanceId to section }
        return section
    }

    /** The start of the song with [videoId], read with [read] unless one of the last few reads was of it. Blocks. */
    fun head(
        videoId: String,
        read: () -> AutomixSection?,
    ): AutomixSection? {
        synchronized(lock) { heads[videoId]?.let { return it } }
        val section = read() ?: return null
        synchronized(lock) {
            heads[videoId] = section
            if (heads.size > CACHED_HEADS) heads.remove(heads.keys.first())
        }
        return section
    }
}

/** A steady beat found in part of a song, in milliseconds of the song's own time. */
data class AutomixBeatGrid(
    val firstBeatMs: Double,
    val periodMs: Double,
    val confidence: Float,
) {
    val bpm: Double get() = 60_000.0 / periodMs

    fun beatAtOrBefore(ms: Double): Double = firstBeatMs + floor((ms - firstBeatMs) / periodMs) * periodMs

    fun beatAtOrAfter(ms: Double): Double {
        val before = beatAtOrBefore(ms)
        return if (before >= ms - 0.5) before else before + periodMs
    }
}

/** Loudness and beat of a stretch of a song: the end of the outgoing one or the start of the incoming one. */
class AutomixSection(
    val startMs: Long,
    private val levelsDb: FloatArray,
    val beatGrid: AutomixBeatGrid?,
) {
    val endMs: Long get() = startMs + levelsDb.size * BLOCK_MS

    val audibleStartMs: Long
        get() {
            val first = levelsDb.indexOfFirst { it >= SILENCE_DB }
            return if (first < 0) endMs else startMs + first * BLOCK_MS
        }

    val audibleEndMs: Long
        get() {
            val last = levelsDb.indexOfLast { it >= SILENCE_DB }
            return if (last < 0) startMs else startMs + (last + 1) * BLOCK_MS
        }

    /**
     * Where the outro starts: the end of the last second that plays within 6 dB of [referenceDb], or of the loudest
     * second when unknown. A fade-out has dropped that far within its first seconds, while a quiet verse has not.
     */
    fun outroStartMs(referenceDb: Float?): Long {
        val windows = windowLevels() ?: return audibleEndMs
        val reference = referenceDb ?: windows.max()
        val last = windows.indexOfLast { it >= reference - OUTRO_DROP_DB }
        return if (last < 0) startMs else minOf(audibleEndMs, startMs + (last + LOUD_WINDOW_BLOCKS) * BLOCK_MS)
    }

    /** Start of the first second that plays within 9 dB of [referenceDb], or of the loudest second when unknown. */
    fun loudStartMs(referenceDb: Float?): Long {
        val windows = windowLevels() ?: return audibleStartMs
        val reference = referenceDb ?: windows.max()
        val first = windows.indexOfFirst { it >= reference - LOUD_DROP_DB }
        return if (first < 0) audibleEndMs else maxOf(audibleStartMs, startMs + first * BLOCK_MS)
    }

    private fun windowLevels(): FloatArray? {
        if (levelsDb.size < LOUD_WINDOW_BLOCKS) return null
        val windows = FloatArray(levelsDb.size - LOUD_WINDOW_BLOCKS + 1)
        var energy = 0.0
        for (index in levelsDb.indices) {
            energy += power(levelsDb[index])
            if (index >= LOUD_WINDOW_BLOCKS) energy -= power(levelsDb[index - LOUD_WINDOW_BLOCKS])
            if (index >= LOUD_WINDOW_BLOCKS - 1) windows[index - LOUD_WINDOW_BLOCKS + 1] = decibels(energy / LOUD_WINDOW_BLOCKS)
        }
        return windows
    }
}

/**
 * Reads 16-bit PCM from part of a song: loudness in 100 ms blocks, and a spectral-flux onset curve from which it
 * estimates tempo and beat positions.
 */
class AutomixSectionAnalyzer(
    private val sampleRate: Int,
    private val channels: Int,
    private val startMs: Double,
) {
    private val blockFrames = (sampleRate * BLOCK_MS / 1_000L).toInt().coerceAtLeast(1)
    private var levels = FloatArray(320)
    private var levelCount = 0
    private var blockEnergy = 0.0
    private var blockFill = 0
    private var channelIndex = 0
    private var monoSum = 0f
    private val history = FloatArray(FRAME_SIZE)
    private var historyIndex = 0
    private var frames = 0L
    private val window = FloatArray(FRAME_SIZE) { (0.5 - 0.5 * cos(2.0 * PI * it / FRAME_SIZE)).toFloat() }
    private val frame = DoubleArray(FRAME_SIZE)
    private val spectrum = RealSpectrum(FRAME_SIZE)
    private val bins = minOf(FRAME_SIZE / 2, MAX_ONSET_HZ * FRAME_SIZE / sampleRate.coerceAtLeast(1))
    private val kickBins = (KICK_MAX_HZ * FRAME_SIZE / sampleRate.coerceAtLeast(1)).coerceIn(1, bins)
    private val previous = FloatArray(bins + 1)
    private var hasPrevious = false
    private var onsets = FloatArray(4_096)
    private var kickOnsets = FloatArray(4_096)
    private var onsetCount = 0

    fun addPcm16(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ) {
        var index = offset
        val end = offset + length - 1
        while (index < end) {
            addSample(((data[index].toInt() and 0xFF) or (data[index + 1].toInt() shl 8)).toShort().toInt())
            index += 2
        }
    }

    fun addSample(sample: Int) {
        blockEnergy += sample.toDouble() * sample
        monoSum += sample
        if (++channelIndex < channels) return
        channelIndex = 0
        val mono = monoSum / channels / 32_768f
        monoSum = 0f
        if (++blockFill == blockFrames) closeBlock()
        history[historyIndex] = mono
        if (++historyIndex == FRAME_SIZE) historyIndex = 0
        frames++
        if (frames >= FRAME_SIZE && (frames - FRAME_SIZE) % HOP_SIZE == 0L) onsetFrame()
    }

    fun finish(): AutomixSection? {
        if (levelCount < LOUD_WINDOW_BLOCKS) return null
        return AutomixSection(startMs.roundToLong(), levels.copyOf(levelCount), beatGrid())
    }

    private fun closeBlock() {
        if (levelCount == levels.size) levels = levels.copyOf(levels.size * 2)
        levels[levelCount++] = decibels(blockEnergy / (blockFrames.toDouble() * channels) / FULL_SCALE_SQUARED)
        blockEnergy = 0.0
        blockFill = 0
    }

    private fun onsetFrame() {
        for (index in 0 until FRAME_SIZE) {
            val sample = history[(historyIndex + index).let { if (it >= FRAME_SIZE) it - FRAME_SIZE else it }]
            frame[index] = (sample * window[index]).toDouble()
        }
        val magnitudes = spectrum.magnitudes(frame, bins)
        var flux = 0f
        var kickFlux = 0f
        for (bin in 1..bins) {
            val compressed = ln(1.0 + 100.0 * magnitudes[bin]).toFloat()
            if (hasPrevious && compressed > previous[bin]) {
                flux += compressed - previous[bin]
                if (bin <= kickBins) kickFlux += compressed - previous[bin]
            }
            previous[bin] = compressed
        }
        hasPrevious = true
        if (onsetCount == onsets.size) {
            onsets = onsets.copyOf(onsets.size * 2)
            kickOnsets = kickOnsets.copyOf(kickOnsets.size * 2)
        }
        onsets[onsetCount] = flux
        kickOnsets[onsetCount++] = kickFlux
    }

    private fun beatGrid(): AutomixBeatGrid? {
        val framesPerSecond = sampleRate.toDouble() / HOP_SIZE
        if (onsetCount < framesPerSecond * MIN_GRID_SECONDS) return null
        val radius = (framesPerSecond * 0.4).roundToInt().coerceAtLeast(1)
        val full = localPeaks(onsets.copyOf(onsetCount), radius)
        val kick = localPeaks(kickOnsets.copyOf(onsetCount), radius)
        val fullMean = full.average().toFloat()
        val kickMean = kick.average().toFloat()
        if (fullMean < MIN_ONSET_STRENGTH) return null
        // Kick drums usually mark the beat, while hi-hats and snares often fall between beats.
        val envelope =
            FloatArray(onsetCount) {
                full[it] / fullMean + if (kickMean >= MIN_KICK_STRENGTH) KICK_WEIGHT * kick[it] / kickMean else 0f
            }
        val energy = envelope.sumOf { it.toDouble() * it } / envelope.size
        if (energy <= 1e-12) return null
        val minLag = floor(60.0 * framesPerSecond / MAX_BPM).toInt().coerceAtLeast(2)
        val maxLag = (60.0 * framesPerSecond / MIN_BPM).roundToInt().coerceAtMost(envelope.size / 3)
        if (maxLag <= minLag + 2) return null
        val correlation = DoubleArray(maxLag + 2)
        for (lag in minLag - 1..maxLag + 1) correlation[lag] = autocorrelation(envelope, lag) / energy
        var bestLag = -1
        var bestScore = 0.0
        for (lag in minLag..maxLag) {
            val bpm = 60.0 * framesPerSecond / lag
            val score = correlation[lag] * exp(-0.5 * (log2(bpm / TEMPO_PRIOR_BPM) / 0.9).let { it * it })
            if (correlation[lag] > correlation[lag - 1] && correlation[lag] >= correlation[lag + 1] && score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        if (bestLag < 0) return null
        val confidence = correlation[bestLag].toFloat()
        var period = bestLag + parabolicOffset(correlation[bestLag - 1], correlation[bestLag], correlation[bestLag + 1])
        var phase = bestPhase(envelope, period)
        repeat(2) {
            val refined = refine(envelope, phase, period) ?: return@repeat
            phase = refined.first
            period = refined.second
        }
        val hopMs = 1_000.0 * HOP_SIZE / sampleRate
        val frameCenterMs = 1_000.0 * (FRAME_SIZE / 2) / sampleRate
        return AutomixBeatGrid(startMs + phase * hopMs + frameCenterMs, period * hopMs, confidence)
    }

    private fun bestPhase(
        envelope: FloatArray,
        period: Double,
    ): Double {
        var bestPhase = 0.0
        var bestScore = -1.0
        var phase = 0.0
        while (phase < period) {
            var score = 0.0
            var beat = phase
            while (beat < envelope.size - 1) {
                score += interpolate(envelope, beat)
                beat += period
            }
            if (score > bestScore) {
                bestScore = score
                bestPhase = phase
            }
            phase += 0.25
        }
        return bestPhase
    }

    private fun refine(
        envelope: FloatArray,
        phase: Double,
        period: Double,
    ): Pair<Double, Double>? {
        val mean = envelope.average()
        val radius = (period * 0.15).roundToInt().coerceAtLeast(1)
        var count = 0
        var sumK = 0.0
        var sumT = 0.0
        var sumKK = 0.0
        var sumKT = 0.0
        var k = 0
        while (true) {
            val predicted = phase + k * period
            if (predicted >= envelope.size - 1) break
            val center = predicted.roundToInt()
            var best = -1
            for (index in maxOf(1, center - radius)..minOf(envelope.size - 2, center + radius)) {
                if (best < 0 || envelope[index] > envelope[best]) best = index
            }
            if (best > 0 && envelope[best] > mean) {
                val time = best + parabolicOffset(envelope[best - 1].toDouble(), envelope[best].toDouble(), envelope[best + 1].toDouble())
                count++
                sumK += k
                sumT += time
                sumKK += k.toDouble() * k
                sumKT += k * time
            }
            k++
        }
        if (count < 8) return null
        val denominator = count * sumKK - sumK * sumK
        if (abs(denominator) < 1e-9) return null
        val slope = (count * sumKT - sumK * sumT) / denominator
        if (abs(slope - period) > period * 0.05) return null
        val intercept = (sumT - slope * sumK) / count
        return (intercept - floor(intercept / slope) * slope) to slope
    }
}

/** When and how AutoMix mixes one song into the next. All times are in each song's own milliseconds. */
data class AutomixPlan(
    /** Position in the outgoing song where the incoming song starts. */
    val startAtMs: Long,
    /** Length of the mix, in the outgoing song's time. */
    val lengthMs: Long,
    /** Position in the incoming song to start from. */
    val incomingStartMs: Long,
    /** Tempo factor for the incoming song while the two overlap; 1 when they are not beat-matched. */
    val incomingTempo: Float,
    val beatMatched: Boolean,
    /** The outgoing song's beats, so a mix that has to start late still starts on one. */
    val outgoingGrid: AutomixBeatGrid? = null,
    /** Where the outgoing song's audio ends, which can be after the mix when a long outro is left out. */
    val outgoingEndMs: Long = startAtMs + lengthMs,
) {
    val endAtMs: Long get() = startAtMs + lengthMs

    /**
     * This plan, or a shorter mix when it cannot start before [earliestMs]: in step from the next outgoing beat while
     * a few beats of it are left, otherwise a quick blend at the incoming song's own tempo, so a seek near the end
     * still mixes. Null when too little of the song is left to mix at all.
     */
    fun startingNoEarlierThan(earliestMs: Long): AutomixPlan? {
        if (startAtMs >= earliestMs) return this
        val grid = outgoingGrid
        if (beatMatched && grid != null) {
            val beat = grid.beatAtOrAfter(earliestMs.toDouble()).roundToLong()
            if (endAtMs - beat >= MIN_LATE_MIX_BEATS * grid.periodMs) return copy(startAtMs = beat, lengthMs = endAtMs - beat)
        }
        val end = maxOf(endAtMs, minOf(outgoingEndMs, earliestMs + MIN_BLEND_MS))
        if (end - earliestMs < MIN_LATE_BLEND_MS) return null
        return copy(startAtMs = earliestMs, lengthMs = end - earliestMs, incomingTempo = 1f, beatMatched = false)
    }
}

/**
 * Plans a mix from the end of [outgoing] into the start of [incoming], the way a DJ would: over the outgoing song's
 * outro and the incoming song's intro, beat-matched over 8, 16 or 32 beats when both songs keep a steady, compatible
 * tempo, otherwise as a blend of 4 to 12 seconds. A long outro is mixed from its start, so the next song comes in as
 * this one winds down, and a few seconds of it may be left out after the mix. Silence at the end of the outgoing song
 * and the start of the incoming one is skipped.
 */
fun planAutomix(
    outgoing: AutomixSection,
    incoming: AutomixSection,
    outgoingBodyDb: Float? = null,
): AutomixPlan {
    val outEnd = outgoing.audibleEndMs
    val outroStart = outgoing.outroStartMs(outgoingBodyDb)
    val inStart = incoming.audibleStartMs
    val intro = (incoming.loudStartMs(null) - inStart).coerceAtLeast(0L)
    val outGrid = outgoing.beatGrid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE }
    val inGrid = incoming.beatGrid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE }
    val match = if (outGrid != null && inGrid != null) automixTempoMatch(outGrid.bpm, inGrid.bpm) else null
    if (outGrid != null && inGrid != null && match != null) {
        val beat = outGrid.periodMs
        val lastBeat = outGrid.beatAtOrBefore(outEnd.toDouble())
        val available = floor((lastBeat - outgoing.startMs) / beat).toInt() - 1
        val outroBeats = (lastBeat - minOf(outroStart.toDouble(), lastBeat)) / beat
        val introBeats = intro / inGrid.periodMs
        var beats = if (outroBeats >= 24 || introBeats >= 24) LONG_MIX_BEATS else MIX_BEATS
        while (beats > SHORT_MIX_BEATS && (beats > available || beats * beat > MAX_MIX_MS)) beats /= 2
        if (beats <= available && beats * beat <= MAX_MIX_MS) {
            // The mix starts a whole number of phrases before the last beat: where a long outro starts, else so it ends there.
            val outroPhrases = ceil(outroBeats / PHRASE_BEATS).toInt() * PHRASE_BEATS
            val span = minOf(maxOf(beats, outroPhrases), beats + MAX_CUT_BEATS, available / PHRASE_BEATS * PHRASE_BEATS)
            val start = lastBeat - span * beat
            val entryGrid = AutomixBeatGrid(inGrid.firstBeatMs, inGrid.periodMs * match.incomingBeatsPerOutgoingBeat, inGrid.confidence)
            val entry = entryGrid.beatAtOrAfter(inStart - entryGrid.periodMs * 0.25).coerceAtLeast(0.0)
            val startMs = start.roundToLong()
            return AutomixPlan(
                startMs,
                (start + beats * beat).roundToLong() - startMs,
                entry.roundToLong(),
                match.tempo,
                beatMatched = true,
                outgoingGrid = outGrid,
                outgoingEndMs = outEnd,
            )
        }
    }
    return automixBlend(outgoing.startMs, outEnd, outroStart, intro, inStart)
}

/** A plan for when only the outgoing song could be read, or neither: a blend over its outro, or its last seconds. */
fun fallbackAutomixPlan(
    outgoing: AutomixSection?,
    outgoingDurationMs: Long,
    outgoingBodyDb: Float? = null,
): AutomixPlan {
    val end = outgoing?.audibleEndMs ?: outgoingDurationMs
    return automixBlend(outgoing?.startMs ?: 0L, end, outgoing?.outroStartMs(outgoingBodyDb) ?: end, 0L, 0L)
}

/**
 * A blend as long as the longer of the outgoing song's outro and the incoming song's intro, within 4 to 12 seconds.
 * It starts with a long outro and otherwise ends where the outgoing song's audio does, leaving out at most 8 seconds.
 */
private fun automixBlend(
    sectionStartMs: Long,
    endMs: Long,
    outroStartMs: Long,
    introMs: Long,
    incomingStartMs: Long,
): AutomixPlan {
    val outro = (endMs - outroStartMs).coerceAtLeast(0L)
    val length = maxOf(outro, introMs).coerceIn(MIN_BLEND_MS, MAX_BLEND_MS).coerceAtMost(endMs - sectionStartMs).coerceAtLeast(0L)
    val start = minOf(outroStartMs, endMs - length).coerceAtLeast(endMs - length - MAX_CUT_MS).coerceAtLeast(sectionStartMs)
    return AutomixPlan(start, length, incomingStartMs, 1f, beatMatched = false, outgoingEndMs = endMs)
}

data class AutomixTempoMatch(
    /** Factor applied to the incoming song's speed so its beats line up with the outgoing song's. */
    val tempo: Float,
    /** 1, or 2 / 0.5 when one song runs at double or half the other's tempo. */
    val incomingBeatsPerOutgoingBeat: Double,
)

fun automixTempoMatch(
    outgoingBpm: Double,
    incomingBpm: Double,
): AutomixTempoMatch? =
    listOf(1.0, 2.0, 0.5)
        .map { multiple -> AutomixTempoMatch((outgoingBpm * multiple / incomingBpm).toFloat(), multiple) }
        .minBy { abs(ln(it.tempo.toDouble())) }
        .takeIf { abs(it.tempo - 1f) <= MAX_STRETCH }

/** Equal-power gains for the outgoing and incoming song at [progress] through a mix. */
fun automixGains(progress: Float): Pair<Float, Float> {
    val angle = progress.coerceIn(0f, 1f) * PI.toFloat() / 2f
    return cos(angle) to sin(angle)
}

/**
 * Cutoff of the high-pass filter on the [incoming] or outgoing song [progress] through a mix, or 0 when it plays
 * unfiltered. The incoming song comes in without its bass and takes the bass over around the middle of the mix, as
 * DJs swap basslines, so two kick drums and basslines never play over each other.
 */
fun automixLowCutHz(
    progress: Float,
    incoming: Boolean,
): Float {
    val amount =
        if (incoming) {
            1f - (progress - INCOMING_BASS_FROM) / BASS_SWAP_SPAN
        } else {
            (progress - OUTGOING_BASS_FROM) / BASS_SWAP_SPAN
        }.coerceIn(0f, 1f)
    return if (amount <= 0f) 0f else LOW_CUT_OFF_HZ * (LOW_CUT_HZ / LOW_CUT_OFF_HZ).pow(amount)
}

/** A second-order high-pass filter on interleaved samples whose cutoff can move while it runs, for AutoMix. */
class AutomixLowCutFilter(
    val sampleRate: Int,
    val channels: Int,
) {
    private val low = FloatArray(channels)
    private val band = FloatArray(channels)
    private var a1 = 0f
    private var a2 = 0f
    private var a3 = 0f

    var cutoffHz = 0f
        private set

    /** Moves the cutoff; 0 turns the filter off and clears its state. */
    fun setCutoff(hz: Float) {
        if (hz == cutoffHz) return
        cutoffHz = hz
        if (hz <= 0f) {
            low.fill(0f)
            band.fill(0f)
            return
        }
        val g = tan(PI * hz.coerceAtMost(sampleRate * 0.45f) / sampleRate).toFloat()
        a1 = 1f / (1f + g * (g + BUTTERWORTH_DAMPING))
        a2 = g * a1
        a3 = g * a2
    }

    fun process(
        sample: Float,
        channel: Int,
    ): Float {
        if (cutoffHz <= 0f) return sample
        // A state-variable filter, which stays stable while its cutoff sweeps.
        val v3 = sample - low[channel]
        val v1 = a1 * band[channel] + a2 * v3
        val v2 = low[channel] + a2 * band[channel] + a3 * v3
        band[channel] = flushDenormal(2f * v1 - band[channel])
        low[channel] = flushDenormal(2f * v2 - low[channel])
        return sample - BUTTERWORTH_DAMPING * v1 - v2
    }

    private fun flushDenormal(value: Float): Float = if (abs(value) < 1e-15f) 0f else value
}

private const val BUTTERWORTH_DAMPING = 1.4142135f

/** Records in the playback event log how AutoMix plans to mix into the song [incomingVideoId], and why. */
fun logAutomixPlan(
    plan: AutomixPlan,
    outgoing: AutomixSection?,
    incoming: AutomixSection?,
    outgoingBodyDb: Float?,
    incomingVideoId: String?,
) {
    val outGrid = outgoing?.beatGrid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE }
    val inGrid = incoming?.beatGrid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE }
    val message =
        when {
            outgoing == null -> "AutoMix could not read the end of the playing song, so it blends over its last seconds."
            incoming == null -> "AutoMix could not read the start of the next song, so it blends over the outro."
            plan.beatMatched -> "AutoMix mixes in step over ${beatsIn(plan)} beats."
            outGrid == null -> "AutoMix blends: the end of the playing song has no steady beat."
            inGrid == null -> "AutoMix blends: the start of the next song has no steady beat."
            automixTempoMatch(outGrid.bpm, inGrid.bpm) == null -> "AutoMix blends: the tempos are too far apart to mix in step."
            else -> "AutoMix blends: too little of the playing song was read to mix in step."
        }
    val details =
        buildMap {
            put("mixStartsAt", automixTimestamp(plan.startAtMs))
            put("mixLength", automixTimestamp(plan.lengthMs))
            put("nextSongStartsAt", automixTimestamp(plan.incomingStartMs))
            outgoing?.let { put("outro", automixTimestamp((it.audibleEndMs - it.outroStartMs(outgoingBodyDb)).coerceAtLeast(0L))) }
            incoming?.let { put("intro", automixTimestamp((it.loudStartMs(null) - it.audibleStartMs).coerceAtLeast(0L))) }
            outgoing?.beatGrid?.let { put("playingSongBeat", automixBeatDetail(it)) }
            incoming?.beatGrid?.let { put("nextSongBeat", automixBeatDetail(it)) }
            if (plan.beatMatched) put("nextSongTempo", tenths(plan.incomingTempo * 100.0) + "%")
            if (plan.endAtMs < plan.outgoingEndMs) put("leftOutOfOutro", automixTimestamp(plan.outgoingEndMs - plan.endAtMs))
        }
    PlaybackEventLog.info(PlaybackEventKind.PLAYER, message, videoId = incomingVideoId, details = details)
}

/** Records that a mix planned as [planned] started late, as [late], or not at all when [late] is null. */
fun logAutomixLateStart(
    planned: AutomixPlan,
    late: AutomixPlan?,
    incomingVideoId: String?,
) {
    if (late === planned) return
    val message =
        when {
            late == null -> "AutoMix skipped: too little of the playing song was left, so the next song follows at its end."
            late.beatMatched -> "AutoMix started late, in step over ${beatsIn(late)} beats."
            else -> "AutoMix started late, as a quick blend."
        }
    val details =
        buildMap {
            put("plannedStart", automixTimestamp(planned.startAtMs))
            late?.let {
                put("mixStartsAt", automixTimestamp(it.startAtMs))
                put("mixLength", automixTimestamp(it.lengthMs))
            }
        }
    PlaybackEventLog.info(PlaybackEventKind.PLAYER, message, videoId = incomingVideoId, details = details)
}

private fun beatsIn(plan: AutomixPlan): Int = plan.outgoingGrid?.let { (plan.lengthMs / it.periodMs).roundToInt() } ?: 0

private fun automixBeatDetail(grid: AutomixBeatGrid): String = "${tenths(grid.bpm)} BPM, confidence ${tenths(grid.confidence * 100.0)}%"

private fun automixTimestamp(ms: Long): String {
    val tenthsOfSecond = (ms.coerceAtLeast(0L) + 50L) / 100L
    val seconds = tenthsOfSecond / 10L
    val secondsText = (seconds % 60L).toString().padStart(2, '0')
    return "${seconds / 60L}:$secondsText.${tenthsOfSecond % 10L}"
}

private fun tenths(value: Double): String = ((value * 10.0).roundToLong() / 10.0).toString()

/**
 * Speed factor that pulls a song [errorMs] ahead of (positive) or behind (negative) the beat back into step over about
 * a second, for players that cannot start two songs on the same sample.
 */
fun automixPhaseNudge(errorMs: Double): Float {
    if (abs(errorMs) <= PHASE_TOLERANCE_MS) return 1f
    return (1.0 - errorMs / PHASE_CORRECTION_MS).coerceIn(1.0 - MAX_PHASE_NUDGE, 1.0 + MAX_PHASE_NUDGE).toFloat()
}

/** The incoming song's tempo factor [elapsedMs] after the mix ended, gliding from [mixTempo] back to 1. */
fun automixRecoveryTempo(
    mixTempo: Float,
    elapsedMs: Long,
): Float {
    val progress = (elapsedMs.toFloat() / AUTOMIX_TEMPO_RECOVERY_MS).coerceIn(0f, 1f)
    return mixTempo + (1f - mixTempo) * progress
}

private fun localPeaks(
    values: FloatArray,
    radius: Int,
): FloatArray {
    val result = FloatArray(values.size)
    var sum = 0.0
    var count = 0
    var left = 0
    var right = -1
    for (index in values.indices) {
        while (right < minOf(values.size - 1, index + radius)) {
            right++
            sum += values[right]
            count++
        }
        while (left < index - radius) {
            sum -= values[left]
            left++
            count--
        }
        result[index] = (values[index] - (sum / count).toFloat()).coerceAtLeast(0f)
    }
    return result
}

private fun autocorrelation(
    values: FloatArray,
    lag: Int,
): Double {
    var sum = 0.0
    for (index in 0 until values.size - lag) sum += values[index].toDouble() * values[index + lag]
    return sum / (values.size - lag)
}

private fun interpolate(
    values: FloatArray,
    position: Double,
): Double {
    val index = position.toInt()
    val fraction = position - index
    return values[index] * (1.0 - fraction) + values[minOf(index + 1, values.size - 1)] * fraction
}

private fun parabolicOffset(
    left: Double,
    center: Double,
    right: Double,
): Double {
    val denominator = left - 2.0 * center + right
    return if (abs(denominator) < 1e-12) 0.0 else (0.5 * (left - right) / denominator).coerceIn(-0.5, 0.5)
}

/**
 * Magnitude spectrum of a real frame through one complex FFT of half its length, with precomputed twiddles: half the
 * work of a complex FFT of the whole frame, which matters on slow phones that analyze while they play.
 */
private class RealSpectrum(
    private val size: Int,
) {
    private val half = size / 2
    private val real = DoubleArray(half)
    private val imaginary = DoubleArray(half)
    private val magnitudes = DoubleArray(half + 1)
    private val reversed =
        IntArray(half) { index ->
            var result = 0
            var value = index
            var bits = half shr 1
            while (bits > 0) {
                result = (result shl 1) or (value and 1)
                value = value shr 1
                bits = bits shr 1
            }
            result
        }
    private val twiddleReal = DoubleArray(half / 2) { cos(-2.0 * PI * it / half) }
    private val twiddleImaginary = DoubleArray(half / 2) { sin(-2.0 * PI * it / half) }
    private val splitReal = DoubleArray(half) { cos(-2.0 * PI * it / size) }
    private val splitImaginary = DoubleArray(half) { sin(-2.0 * PI * it / size) }

    /** Magnitudes of bins 1..[maxBin] of [input]; valid until the next call. */
    fun magnitudes(
        input: DoubleArray,
        maxBin: Int,
    ): DoubleArray {
        for (index in 0 until half) {
            val target = reversed[index]
            real[target] = input[2 * index]
            imaginary[target] = input[2 * index + 1]
        }
        var length = 2
        while (length <= half) {
            val step = half / length
            val span = length / 2
            var start = 0
            while (start < half) {
                for (k in 0 until span) {
                    val even = start + k
                    val odd = even + span
                    val wReal = twiddleReal[k * step]
                    val wImaginary = twiddleImaginary[k * step]
                    val oddReal = real[odd] * wReal - imaginary[odd] * wImaginary
                    val oddImaginary = real[odd] * wImaginary + imaginary[odd] * wReal
                    real[odd] = real[even] - oddReal
                    imaginary[odd] = imaginary[even] - oddImaginary
                    real[even] += oddReal
                    imaginary[even] += oddImaginary
                }
                start += length
            }
            length = length shl 1
        }
        // The even and odd samples were packed as one complex signal; separate their spectra and recombine them.
        for (bin in 1..minOf(maxBin, half - 1)) {
            val mirror = half - bin
            val evenReal = (real[bin] + real[mirror]) / 2.0
            val evenImaginary = (imaginary[bin] - imaginary[mirror]) / 2.0
            val oddReal = (imaginary[bin] + imaginary[mirror]) / 2.0
            val oddImaginary = (real[mirror] - real[bin]) / 2.0
            val spectrumReal = evenReal + oddReal * splitReal[bin] - oddImaginary * splitImaginary[bin]
            val spectrumImaginary = evenImaginary + oddReal * splitImaginary[bin] + oddImaginary * splitReal[bin]
            magnitudes[bin] = sqrt(spectrumReal * spectrumReal + spectrumImaginary * spectrumImaginary)
        }
        return magnitudes
    }
}

private fun power(db: Float): Double = if (db <= -120f) 0.0 else exp(db / 10.0 * ln(10.0))

private fun decibels(meanSquare: Double): Float = if (meanSquare <= 1e-12) -120f else (10.0 * log10(meanSquare)).toFloat()
