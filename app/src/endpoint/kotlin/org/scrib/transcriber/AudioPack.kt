package org.scrib.transcriber

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import java.io.File
import java.nio.ByteOrder

/** Mengecilkan rekaman sebelum dikirim ke PC: AAC 16 kHz mono 32 kbps. Gagal apa pun -> null, file asli yang dikirim. */
object AudioPack {

    private const val RATE = 16000
    private const val BITRATE = 32000

    fun compress(
        audio: ParcelFileDescriptor,
        cancellation: CancellationToken,
        cacheDir: File,
        onProgress: (Int) -> Unit
    ): File? {
        val out = File(cacheDir, "kirim_" + System.currentTimeMillis() + ".m4a")
        var pcm: DecodedAudio? = null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            pcm = AudioDecoder.decodeToPcm16kMono(audio, cancellation, cacheDir)
            if (cancellation.isCancelled) throw CancelledException()
            val total = pcm.sampleCount
            if (total <= 0) return null
            val dup = pcm.samples.duplicate()
            dup.clear()
            dup.order(ByteOrder.nativeOrder())
            val floats = dup.asFloatBuffer()

            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val info = MediaCodec.BufferInfo()
            var track = -1
            var pos = 0
            var inputDone = false
            var outputDone = false
            var lastReport = -1
            while (!outputDone) {
                if (cancellation.isCancelled) throw CancelledException()
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!
                        buffer.clear()
                        val n = minOf(buffer.capacity() / 2, total - pos)
                        if (n <= 0) {
                            codec.queueInputBuffer(index, 0, 0, pos * 1_000_000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            for (i in 0 until n) {
                                var v = floats.get(pos + i)
                                if (v > 1f) v = 1f
                                if (v < -1f) v = -1f
                                buffer.putShort((v * 32767f).toInt().toShort())
                            }
                            codec.queueInputBuffer(index, 0, n * 2, pos * 1_000_000L / RATE, 0)
                            pos += n
                            val p = (pos.toLong() * 100 / total).toInt()
                            if (p != lastReport) {
                                lastReport = p
                                onProgress(p)
                            }
                        }
                    }
                }
                var drained = true
                while (drained) {
                    val index = codec.dequeueOutputBuffer(info, if (inputDone) 10_000L else 0L)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        index >= 0 -> {
                            val data = codec.getOutputBuffer(index)!!
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                            if (info.size > 0 && muxerStarted) {
                                data.position(info.offset)
                                data.limit(info.offset + info.size)
                                muxer.writeSampleData(track, data, info)
                            }
                            codec.releaseOutputBuffer(index, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                                drained = false
                            }
                        }
                        else -> drained = false
                    }
                }
            }
            if (!muxerStarted) {
                out.delete()
                return null
            }
            muxer.stop()
            muxerStarted = false
            return if (out.length() > 0) out else null
        } catch (e: CancelledException) {
            out.delete()
            throw e
        } catch (e: Throwable) {
            out.delete()
            return null
        } finally {
            try { codec?.stop() } catch (e: Throwable) { }
            try { codec?.release() } catch (e: Throwable) { }
            try { if (muxerStarted) muxer?.stop() } catch (e: Throwable) { }
            try { muxer?.release() } catch (e: Throwable) { }
            try { pcm?.close() } catch (e: Throwable) { }
        }
    }
}
