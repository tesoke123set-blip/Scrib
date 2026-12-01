package org.scrib.transcriber

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Memampatkan potongan audio 16 kHz mono menjadi AAC (ADTS) sebelum dikirim ke server PC.
// 10 menit audio jadi sekitar 2 MB, bukan 19 MB WAV mentah.
object AacEncoder {

    private const val MIME = "audio/mp4a-latm"

    private const val BIT_RATE = 32_000

    private const val SAMPLE_RATE = 16_000

    private const val FREQ_INDEX_16K = 8

    private const val TIMEOUT_US = 10_000L

    private const val MAX_SAMPLES_PER_BUFFER = 4096

    private const val DEADLINE_MS = 5L * 60L * 1000L

    fun encodeAdts(samples: ByteBuffer, startSample: Int, sampleCount: Int): ByteArray {
        val floats = samples.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val format = MediaFormat.createAudioFormat(MIME, SAMPLE_RATE, 1)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val codec = MediaCodec.createEncoderByType(MIME)
        val out = ByteArrayOutputStream(sampleCount / 6)
        val startedAt = SystemClock.elapsedRealtime()
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val end = startSample + sampleCount
            var position = startSample
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (SystemClock.elapsedRealtime() - startedAt > DEADLINE_MS) {
                    throw IllegalStateException("Pemampat audio terlalu lama")
                }
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val input = codec.getInputBuffer(index)!!
                        input.clear()
                        input.order(ByteOrder.LITTLE_ENDIAN)
                        val room = minOf(input.capacity() / 2, MAX_SAMPLES_PER_BUFFER)
                        val n = minOf(end - position, room)
                        val ptsUs = (position - startSample).toLong() * 1_000_000L / SAMPLE_RATE
                        if (n <= 0) {
                            codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            for (i in 0 until n) {
                                val v = (floats.get(position + i) * 32767f).toInt().coerceIn(-32768, 32767)
                                input.putShort(v.toShort())
                            }
                            position += n
                            codec.queueInputBuffer(index, 0, n * 2, ptsUs, 0)
                        }
                    }
                }
                var outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                while (outIndex >= 0) {
                    val buffer = codec.getOutputBuffer(outIndex)!!
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (info.size > 0 && !isConfig) {
                        val bytes = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(bytes)
                        out.write(adtsHeader(info.size + 7))
                        out.write(bytes)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                        break
                    }
                    outIndex = codec.dequeueOutputBuffer(info, 0)
                }
            }
        } finally {
            try {
                codec.stop()
            } catch (ignore: Exception) {
            }
            codec.release()
        }
        return out.toByteArray()
    }

    private fun adtsHeader(frameLength: Int): ByteArray {
        val profile = 1
        val channels = 1
        val h = ByteArray(7)
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte()
        h[2] = ((profile shl 6) or (FREQ_INDEX_16K shl 2) or (channels shr 2)).toByte()
        h[3] = (((channels and 3) shl 6) or (frameLength shr 11)).toByte()
        h[4] = ((frameLength and 0x7FF) shr 3).toByte()
        h[5] = (((frameLength and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
        return h
    }
}
