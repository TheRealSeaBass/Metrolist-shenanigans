package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.playback.AutomixLevelMeter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Measures the playing song's loudness for AutoMix, which tells its outro apart from its body. */
@OptIn(UnstableApi::class)
internal class AutomixAudioProcessor : BaseAudioProcessor() {
    @Volatile private var meter: AutomixLevelMeter? = null
    private var meterFormat: AudioProcessor.AudioFormat? = null
    private var streamPeriodUid: Any? = null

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
        output.put(inputBuffer)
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

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val format = inputAudioFormat
        if (format.encoding != C.ENCODING_PCM_16BIT) {
            meter = null
            meterFormat = null
            return
        }
        val periodUid = streamMetadata.periodUid
        if (meter == null || periodUid == null || periodUid != streamPeriodUid || meterFormat != format) {
            meter = AutomixLevelMeter(format.sampleRate, format.channelCount)
            meterFormat = format
        }
        streamPeriodUid = periodUid
    }

    override fun onReset() {
        meter = null
        meterFormat = null
        streamPeriodUid = null
    }
}
