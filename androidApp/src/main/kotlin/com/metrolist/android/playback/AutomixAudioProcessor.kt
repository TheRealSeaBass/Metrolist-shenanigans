package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.playback.AutomixLevelMeter
import com.metrolist.shared.playback.AutomixLowCutFilter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Measures the playing song's loudness for AutoMix, which tells its outro apart from its body, and takes its bass out
 * while a mix hands the bass over to the other song.
 */
@OptIn(UnstableApi::class)
internal class AutomixAudioProcessor : BaseAudioProcessor() {
    @Volatile private var meter: AutomixLevelMeter? = null
    private var meterFormat: AudioProcessor.AudioFormat? = null
    private var streamPeriodUid: Any? = null
    private var lowCut: AutomixLowCutFilter? = null

    /** Cutoff of AutoMix's bass handover on this song; 0 plays it unfiltered. */
    @Volatile var lowCutHz = 0f

    fun bodyDb(): Float? = meter?.bodyDb()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        meter?.let { measure(it, inputBuffer) }
        val output = replaceOutputBuffer(inputBuffer.remaining())
        val filter = lowCut
        val targetHz = lowCutHz
        if (filter == null || (targetHz <= 0f && filter.cutoffHz <= 0f)) {
            output.put(inputBuffer)
        } else {
            filterInto(filter, targetHz, inputBuffer, output.order(ByteOrder.LITTLE_ENDIAN))
        }
        output.flip()
    }

    private fun measure(
        meter: AutomixLevelMeter,
        inputBuffer: ByteBuffer,
    ) {
        var sumSquares = 0.0
        var index = inputBuffer.position()
        while (index + 1 < inputBuffer.limit()) {
            val sample = inputBuffer.getShort(index).toInt()
            sumSquares += (sample * sample).toDouble()
            index += 2
        }
        meter.addPcm16(sumSquares, inputBuffer.remaining() / 2)
    }

    /** Filters the buffer while gliding the cutoff from where it was to [targetHz], so a sweep has no steps. */
    private fun filterInto(
        filter: AutomixLowCutFilter,
        targetHz: Float,
        input: ByteBuffer,
        output: ByteBuffer,
    ) {
        val channels = filter.channels
        val frames = input.remaining() / (2 * channels)
        val fromHz = filter.cutoffHz
        for (frame in 0 until frames) {
            if (frame % LOW_CUT_UPDATE_FRAMES == 0) {
                val fraction = frame.toFloat() / frames
                filter.setCutoff(
                    when {
                        fromHz <= 0f -> targetHz
                        targetHz <= 0f -> fromHz
                        else -> fromHz * (targetHz / fromHz).pow(fraction)
                    },
                )
            }
            for (channel in 0 until channels) {
                val filtered = filter.process(input.getShort().toFloat(), channel).roundToInt()
                output.putShort(filtered.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        }
        while (input.hasRemaining()) output.put(input.get())
        filter.setCutoff(targetHz)
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val format = inputAudioFormat
        if (format.encoding != C.ENCODING_PCM_16BIT) {
            meter = null
            meterFormat = null
            lowCut = null
            return
        }
        val periodUid = streamMetadata.periodUid
        if (meter == null || periodUid == null || periodUid != streamPeriodUid || meterFormat != format) {
            meter = AutomixLevelMeter(format.sampleRate, format.channelCount)
            meterFormat = format
        }
        streamPeriodUid = periodUid
        lowCut = AutomixLowCutFilter(format.sampleRate, format.channelCount)
    }

    override fun onReset() {
        meter = null
        meterFormat = null
        streamPeriodUid = null
        lowCut = null
    }
}

private const val LOW_CUT_UPDATE_FRAMES = 32
