package com.metrolist.android.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import com.metrolist.shared.playback.AutomixSection
import com.metrolist.shared.playback.AutomixSectionAnalyzer
import com.metrolist.shared.playback.SeekableMediaSource
import com.metrolist.shared.playback.ffmpeg.HttpRangeInputStream
import com.metrolist.shared.youtube.playback.PlaybackResource
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val CODEC_TIMEOUT_US = 10_000L

/** Decodes part of a song on its own, off the player, for AutoMix to analyze before it plays. */
internal object AutomixSectionScanner {
    fun scan(
        context: Context,
        resource: PlaybackResource,
        fromMs: Long,
        lengthMs: Long,
        isActive: () -> Boolean,
    ): AutomixSection? {
        if (!resource.isDirectFile || resource.isLive) return null
        // Reading ahead must never take time from the audio threads of the song that is playing.
        val priority = Process.getThreadPriority(Process.myTid())
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        return try {
            decode(context, resource, fromMs, lengthMs, isActive)
        } finally {
            Process.setThreadPriority(priority)
        }
    }

    private fun decode(
        context: Context,
        resource: PlaybackResource,
        fromMs: Long,
        lengthMs: Long,
        isActive: () -> Boolean,
    ): AutomixSection? {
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
            decoder.decodeSection(extractor, (fromMs + lengthMs) * 1_000L, isActive)
        } catch (_: Exception) {
            null
        } finally {
            codec?.let { runCatching { it.stop() } }
            codec?.release()
            extractor.release()
            source?.close()
        }
    }

    private fun MediaCodec.decodeSection(
        extractor: MediaExtractor,
        endUs: Long,
        isActive: () -> Boolean,
    ): AutomixSection? {
        val info = MediaCodec.BufferInfo()
        var analyzer: AutomixSectionAnalyzer? = null
        var floatOutput = false
        var inputEnded = false
        while (isActive()) {
            if (!inputEnded) {
                val inputIndex = dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val size = extractor.readSampleData(checkNotNull(getInputBuffer(inputIndex)), 0)
                    if (size < 0 || extractor.sampleTime >= endUs) {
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
                if (analyzer == null) {
                    val format = outputFormat
                    val encoding =
                        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }
                    if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT) return null
                    floatOutput = encoding == AudioFormat.ENCODING_PCM_FLOAT
                    // Seeks land on the sync sample before the target, so time the analysis from the first decoded frame.
                    analyzer =
                        AutomixSectionAnalyzer(
                            format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                            info.presentationTimeUs / 1_000.0,
                        )
                }
                output.position(info.offset)
                output.limit(info.offset + info.size)
                analyzer.addPcm(output, floatOutput)
            }
            releaseOutputBuffer(outputIndex, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return analyzer?.finish()
        }
        return null
    }

    private fun AutomixSectionAnalyzer.addPcm(
        buffer: ByteBuffer,
        floatOutput: Boolean,
    ) {
        val pcm = buffer.order(ByteOrder.nativeOrder())
        if (floatOutput) {
            val samples = pcm.asFloatBuffer()
            while (samples.hasRemaining()) addSample((samples.get() * 32_768f).toInt().coerceIn(-32_768, 32_767))
        } else {
            val samples = pcm.asShortBuffer()
            while (samples.hasRemaining()) addSample(samples.get().toInt())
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
