package com.metrolist.android.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.metrolist.shared.playback.AutomixTail
import com.metrolist.shared.playback.AutomixTailMeter
import com.metrolist.shared.playback.SeekableMediaSource
import com.metrolist.shared.playback.ffmpeg.HttpRangeInputStream
import com.metrolist.shared.youtube.playback.PlaybackResource
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val CODEC_TIMEOUT_US = 10_000L

internal object AutomixTailScanner {
    fun scan(
        context: Context,
        resource: PlaybackResource,
        fromMs: Long,
        bodyDb: Float?,
        isActive: () -> Boolean,
    ): AutomixTail? {
        if (!resource.isDirectFile || resource.isLive) return null
        val url = resource.url
        val extractor = MediaExtractor()
        var source: SeekableMediaSource? = null
        var codec: MediaCodec? = null
        return try {
            source =
                if (url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)) {
                    HttpRangeInputStream(
                        url = url,
                        requestHeaders = resource.headers,
                        mediaSize = resource.contentLengthBytes?.takeIf { it > 0L } ?: return null,
                        chunkSize = directMediaChunkSize(resource, video = false),
                    )
                } else if (url.startsWith("${LegacyAudioFile.SCHEME}:")) {
                    LegacyAudioSource(Uri.parse(url).path?.let { LegacyAudioFile.fromPath(context, it) } ?: return null)
                } else {
                    null
                }
            when {
                source != null -> extractor.setDataSource(SeekableSourceDataSource(source))
                url.startsWith("/") -> extractor.setDataSource(url)
                else -> extractor.setDataSource(context, Uri.parse(url), null)
            }
            val track =
                (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return null
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            extractor.seekTo(fromMs * 1_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val decoder = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            decoder.decodeTail(extractor, isActive)?.tail(bodyDb)
        } catch (_: Exception) {
            null
        } finally {
            codec?.let { runCatching { it.stop() } }
            codec?.release()
            extractor.release()
            source?.close()
        }
    }

    private fun MediaCodec.decodeTail(
        extractor: MediaExtractor,
        isActive: () -> Boolean,
    ): AutomixTailMeter? {
        val info = MediaCodec.BufferInfo()
        var meter: AutomixTailMeter? = null
        var floatOutput = false
        var inputEnded = false
        while (isActive()) {
            if (!inputEnded) {
                val inputIndex = dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val size = extractor.readSampleData(checkNotNull(getInputBuffer(inputIndex)), 0)
                    if (size < 0) {
                        queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outputIndex = dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
            if (outputIndex < 0) continue
            val output = getOutputBuffer(outputIndex)
            if (output != null && info.size > 0) {
                if (meter == null) {
                    val format = outputFormat
                    val encoding =
                        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }
                    if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT) return null
                    floatOutput = encoding == AudioFormat.ENCODING_PCM_FLOAT
                    meter =
                        AutomixTailMeter(
                            format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                            info.presentationTimeUs / 1_000L,
                        )
                }
                output.position(info.offset)
                output.limit(info.offset + info.size)
                meter.addPcm(output, floatOutput)
            }
            releaseOutputBuffer(outputIndex, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return meter
        }
        return null
    }

    private fun AutomixTailMeter.addPcm(
        buffer: ByteBuffer,
        floatOutput: Boolean,
    ) {
        val pcm = buffer.order(ByteOrder.nativeOrder())
        if (floatOutput) {
            val samples = pcm.asFloatBuffer()
            while (samples.hasRemaining()) addPcm16((samples.get() * 32_768f).toInt())
        } else {
            val samples = pcm.asShortBuffer()
            while (samples.hasRemaining()) addPcm16(samples.get().toInt())
        }
    }
}

private class SeekableSourceDataSource(
    private val source: SeekableMediaSource,
) : MediaDataSource() {
    override fun readAt(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        size: Int,
    ): Int {
        if (source.mediaSize?.let { position >= it } == true) return -1
        if (size == 0) return 0
        return source.readAtMediaPosition(position, buffer, offset, size)
    }

    override fun getSize(): Long = source.mediaSize ?: -1L

    override fun close() = Unit
}
