package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.playback.AUTOMIX_MAX_LEADING_TRIM_MS
import com.metrolist.shared.playback.AUTOMIX_SILENCE_PEAK
import com.metrolist.shared.playback.AutomixLevelMeter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

private const val LEADING_TRIM_START_WINDOW_US = 500_000L

@OptIn(UnstableApi::class)
internal class AutomixAudioProcessor : BaseAudioProcessor() {
    @Volatile private var meter: AutomixLevelMeter? = null
    private var meterFormat: AudioProcessor.AudioFormat? = null
    private var streamPeriodUid: Any? = null

    @Volatile private var trimArmed = false
    private var trimming = false
    private var trimmedFrames = 0L

    @Volatile
    var skippedFrames = 0L
        private set

    fun bodyDb(): Float? = meter?.bodyDb()

    fun trimNextStreamStart() {
        trimArmed = true
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        if (trimming) trimLeadingSilence(inputBuffer)
        if (!inputBuffer.hasRemaining()) return
        meter?.let { measure(it, inputBuffer) }
        val output = replaceOutputBuffer(inputBuffer.remaining())
        output.put(inputBuffer)
        output.flip()
    }

    private fun trimLeadingSilence(inputBuffer: ByteBuffer) {
        val frameBytes = inputAudioFormat.bytesPerFrame
        var position = inputBuffer.position()
        while (position + frameBytes <= inputBuffer.limit()) {
            var peak = 0
            for (channel in 0 until inputAudioFormat.channelCount) {
                peak = maxOf(peak, abs(inputBuffer.getShort(position + channel * 2).toInt()))
            }
            if (peak > AUTOMIX_SILENCE_PEAK) break
            position += frameBytes
        }
        val frames = (position - inputBuffer.position()) / frameBytes
        trimmedFrames += frames
        skippedFrames += frames
        if (position < inputBuffer.limit() || trimmedFrames * 1_000L >= AUTOMIX_MAX_LEADING_TRIM_MS * inputAudioFormat.sampleRate) {
            trimming = false
            trimArmed = false
        }
        inputBuffer.position(position)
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

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        skippedFrames = 0L
        trimmedFrames = 0L
        val format = inputAudioFormat
        if (format.encoding != C.ENCODING_PCM_16BIT) {
            meter = null
            meterFormat = null
            trimming = false
            return
        }
        val periodUid = streamMetadata.periodUid
        if (meter == null || periodUid == null || periodUid != streamPeriodUid || meterFormat != format) {
            meter = AutomixLevelMeter(format.sampleRate, format.channelCount)
            meterFormat = format
        }
        streamPeriodUid = periodUid
        if (streamMetadata.positionOffsetUs >= LEADING_TRIM_START_WINDOW_US) trimArmed = false
        trimming = trimArmed
    }

    override fun onReset() {
        meter = null
        meterFormat = null
        streamPeriodUid = null
        trimming = false
        trimmedFrames = 0L
        skippedFrames = 0L
    }
}

@OptIn(UnstableApi::class)
internal fun AudioProcessorChain.countingSkippedFrames(automix: AutomixAudioProcessor): AudioProcessorChain {
    val chain = this
    return object : AudioProcessorChain by chain {
        override fun getSkippedOutputFrameCount(): Long = chain.skippedOutputFrameCount + automix.skippedFrames
    }
}
