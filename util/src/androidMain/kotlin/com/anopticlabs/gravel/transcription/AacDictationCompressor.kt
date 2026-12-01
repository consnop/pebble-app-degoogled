package com.anopticlabs.gravel.transcription

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * [DictationAudioCompressor] as AAC-LC in an MPEG-4 file (`.m4a`), through the platform's
 * encoder and muxer, both present on every Android version Gravel supports. At [BIT_RATE] a
 * second of speech is 4 KB, an eighth of the PCM. The muxer writes only to a file, so each
 * call goes through a temporary one in [tempDir].
 */
class AacDictationCompressor(private val tempDir: File) : DictationAudioCompressor {
    private companion object {
        const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        const val BIT_RATE = 32_000
        const val TIMEOUT_US = 10_000L
    }

    override suspend fun compress(pcm16: ByteArray, sampleRate: Int): AudioUpload = withContext(Dispatchers.IO) {
        val file = File.createTempFile("dictation", ".m4a", tempDir)
        try {
            encode(pcm16, sampleRate, file)
            AudioUpload(file.readBytes(), "dictation.m4a", "audio/mp4")
        } finally {
            file.delete()
        }
    }

    private fun CoroutineScope.encode(pcm: ByteArray, sampleRate: Int, file: File) {
        val format = MediaFormat.createAudioFormat(MIME, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
        }
        val codec = MediaCodec.createEncoderByType(MIME)
        var muxer: MediaMuxer? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val out = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            val info = MediaCodec.BufferInfo()
            var track = -1
            var offset = 0
            var inputDone = false
            while (true) {
                ensureActive()
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val buffer = checkNotNull(codec.getInputBuffer(index))
                        buffer.clear()
                        // Whole 16-bit samples only, so a buffer never splits one.
                        val size = minOf(buffer.remaining(), pcm.size - offset) and 1.inv()
                        buffer.put(pcm, offset, size)
                        val presentationUs = (offset / 2).toLong() * 1_000_000L / sampleRate
                        offset += size
                        inputDone = offset >= pcm.size
                        codec.queueInputBuffer(index, 0, size, presentationUs, if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = out.addTrack(codec.outputFormat)
                    out.start()
                } else if (index >= 0) {
                    // The codec config travels in the track format; the muxer takes only frames.
                    val isFrame = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0
                    if (isFrame) {
                        check(track >= 0) { "encoder produced a frame before its format" }
                        val buffer = checkNotNull(codec.getOutputBuffer(index))
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        out.writeSampleData(track, buffer, info)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            out.stop()
        } finally {
            runCatching { codec.stop() }
            codec.release()
            // A muxer stopped above releases cleanly; one left started by a failure throws from its stop.
            muxer?.let { runCatching { it.release() } }
        }
    }
}
