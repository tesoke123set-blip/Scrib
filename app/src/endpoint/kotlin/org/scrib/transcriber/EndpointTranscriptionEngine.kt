package org.scrib.transcriber

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.opentranscribe.api.ErrorType
import org.opentranscribe.api.ITranscriptionCallback
import org.opentranscribe.api.StreamRequest
import org.opentranscribe.api.TranscriberCapabilities
import org.opentranscribe.api.TranscriptionRequest

class EndpointTranscriptionEngine(
    private val appContext: Context,
    private val settings: EndpointSettings
) : TranscriptionEngine {

    fun matches(other: EndpointSettings): Boolean =
        other.apiKey == settings.apiKey && other.model == settings.model &&
            other.provider == settings.provider && other.normalizedBaseUrl == settings.normalizedBaseUrl

    private val transport: EndpointTransport get() = settings.transport

    private val target: String
        get() = "${settings.provider} ${settings.host} model=${settings.model}"

    override fun transcribe(
        audio: ParcelFileDescriptor,
        request: TranscriptionRequest?,
        callback: ITranscriptionCallback,
        cancellation: CancellationToken
    ) {
        try {
            val range = request.rangeOrNull()
            val segments = transcribeToSegments(
                audio,
                request?.languageHint,
                cancellation,
                onPartial = { partial ->
                    try {
                        callback.onTranscriptionProgress(partial)
                    } catch (ignore: Exception) {
                    }
                },
                range = range
            ).filterOverlapping(range)
            callback.emitSegments(segments)
            callback.onTranscriptionResult(segments.format(TranscriptFormat.TXT))
        } catch (e: CancelledException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.CANCELLED))
        } catch (e: ModelNotAvailableException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.MODEL_NOT_AVAILABLE, e.message))
        } catch (e: DecodeException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.DECODE_FAILED, e.message))
        } catch (e: Throwable) {
            callback.onTranscriptionError(transcriptionError(ErrorType.UNEXPECTED, e.message))
        }
    }

    override fun openStream(request: StreamRequest?, callback: ITranscriptionCallback): AudioStream {
        val language = request?.languageHint?.takeIf { it.isNotEmpty() }
        return AudioStream(request, callback) { samples, sampleCount, _, prompt, _ ->
            val wav = WavWriter.encode(samples, sampleCount, SAMPLE_RATE)
            val transcript = try {
                transport.transcribe(settings, wav, language, prompt, null)
            } catch (e: Throwable) {
                Log.w(TAG, "Stream segment failed ($target): ${e.message}", e)
                throw e
            }
            TranscribedSegment(Dictionary.applyReplacements(appContext, transcript.text), language)
        }
    }

    override fun transcribeToSegments(
        audio: ParcelFileDescriptor,
        languageHint: String?,
        cancellation: CancellationToken,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit,
        onMetrics: (TranscriptionMetrics) -> Unit,
        range: AudioRange?
    ): List<TranscriptSegment> {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            if (cancellation.isCancelled) {
                throw CancelledException()
            }
            if (range == null) {
                val direct = DirectJob.tryRun(settings, audio, null, languageHint, cancellation, onProgress, onPartial)
                if (direct != null) {
                    return direct
                }
            }
            val rangeStartMs = range?.startMs?.coerceAtLeast(0L) ?: 0L
            val knownEndMs = range?.endMs ?: AudioDecoder.probeDurationMs(audio)
            if (knownEndMs != null && knownEndMs - rangeStartMs > 0L) {
                return transcribeChunked(
                    audio, rangeStartMs, knownEndMs, languageHint, cancellation,
                    onProgress, onPartial, onMetrics, range, startedAt
                )
            }
            val pcm = try {
                AudioDecoder.decodeToPcm16kMono(audio, cancellation, appContext.cacheDir, range)
            } catch (e: CancelledException) {
                throw e
            } catch (e: Throwable) {
                throw DecodeException(e.message ?: "Cannot decode the audio")
            }
            try {
                if (cancellation.isCancelled) {
                    throw CancelledException()
                }
                if (pcm.sampleCount == 0) {
                    throw DecodeException("No audio decoded")
                }

                val audioDurationMs = pcm.sampleCount.toLong() * 1000L / SAMPLE_RATE
                val decodeMs = SystemClock.elapsedRealtime() - startedAt
                onMetrics(TranscriptionMetrics(audioDurationMs = audioDurationMs, decodeMs = decodeMs))
                onProgress(0)

                val chunkSamples = CHUNK_SECONDS * SAMPLE_RATE
                val chunkCount = (pcm.sampleCount + chunkSamples - 1) / chunkSamples
                val parts = ArrayList<TranscriptSegment>()
                val shown = StringBuilder()
                for (index in 0 until chunkCount) {
                    if (cancellation.isCancelled) {
                        throw CancelledException()
                    }
                    val start = index * chunkSamples
                    val count = minOf(chunkSamples, pcm.sampleCount - start)
                    val wav = try {
                        chunkPayload(pcm.samples, start, count)
                    } catch (e: IllegalArgumentException) {
                        throw DecodeException(e.message ?: "Recording is too long")
                    }
                    val transcript = try {
                        transport.transcribe(settings, wav, languageHint, null, cancellation)
                    } catch (e: CancelledException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "Request failed ($target, chunk $index/$chunkCount): ${e.message}", e)
                        throw e
                    }
                    val text = transcript.text.trim()
                    if (text.isNotEmpty()) {
                        val startMs = start.toLong() * 1000L / SAMPLE_RATE
                        val endMs = (start + count).toLong() * 1000L / SAMPLE_RATE
                        val cleaned = Dictionary.applyReplacements(appContext, text)
                        parts.add(TranscriptSegment(startMs = startMs, endMs = endMs, text = cleaned, words = emptyList()))
                        if (shown.isNotEmpty()) shown.append("\n")
                        shown.append(cleaned)
                        onPartial(shown.toString())
                    }
                    onProgress(10 + 90 * (index + 1) / chunkCount)
                }
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                onMetrics(
                    TranscriptionMetrics(
                        audioDurationMs = audioDurationMs,
                        decodeMs = decodeMs,
                        inferenceMs = elapsedMs - decodeMs,
                        totalMs = elapsedMs
                    )
                )
                if (parts.isEmpty()) {
                    return emptyList()
                }
                return finishSegments(parts).rebasedToOriginal(range)
            } finally {
                pcm.close()
            }
        } finally {
            try {
                audio.close()
            } catch (ignore: Exception) {
            }
        }
    }

    private fun transcribeChunked(
        audio: ParcelFileDescriptor,
        startMs: Long,
        endMs: Long,
        languageHint: String?,
        cancellation: CancellationToken,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit,
        onMetrics: (TranscriptionMetrics) -> Unit,
        range: AudioRange?,
        startedAt: Long
    ): List<TranscriptSegment> {
        val totalMs = endMs - startMs
        val chunkMs = CHUNK_SECONDS * 1000L
        val chunkCount = ((totalMs + chunkMs - 1) / chunkMs).toInt()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        var upcoming: java.util.concurrent.Future<DecodedAudio>? = null
        fun decodeChunk(index: Int): java.util.concurrent.Future<DecodedAudio> {
            val from = startMs + index * chunkMs
            val to = minOf(endMs, from + chunkMs)
            return executor.submit(
                java.util.concurrent.Callable<DecodedAudio> {
                    AudioDecoder.decodeToPcm16kMono(audio, cancellation, appContext.cacheDir, AudioRange(from, to))
                }
            )
        }
        val parts = ArrayList<TranscriptSegment>()
        val shown = StringBuilder()
        var waitedMs = 0L
        try {
            onMetrics(TranscriptionMetrics(audioDurationMs = totalMs, decodeMs = 0L))
            onProgress(0)
            upcoming = decodeChunk(0)
            for (index in 0 until chunkCount) {
                if (cancellation.isCancelled) {
                    throw CancelledException()
                }
                val waitStart = SystemClock.elapsedRealtime()
                val pcm = try {
                    upcoming!!.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    val cause = e.cause
                    if (cause is CancelledException) {
                        throw cause
                    }
                    throw DecodeException(cause?.message ?: "Cannot decode the audio")
                }
                waitedMs += SystemClock.elapsedRealtime() - waitStart
                upcoming = if (index + 1 < chunkCount) decodeChunk(index + 1) else null
                try {
                    if (pcm.sampleCount > 0) {
                        val payload = try {
                            chunkPayload(pcm.samples, 0, pcm.sampleCount)
                        } catch (e: IllegalArgumentException) {
                            throw DecodeException(e.message ?: "Recording is too long")
                        }
                        val transcript = try {
                            transport.transcribe(settings, payload, languageHint, null, cancellation)
                        } catch (e: CancelledException) {
                            throw e
                        } catch (e: Throwable) {
                            Log.w(TAG, "Request failed (" + target + ", chunk " + index + "/" + chunkCount + "): " + e.message, e)
                            throw e
                        }
                        val text = transcript.text.trim()
                        if (text.isNotEmpty()) {
                            val relStart = index * chunkMs
                            val relEnd = relStart + pcm.sampleCount.toLong() * 1000L / SAMPLE_RATE
                            val cleaned = Dictionary.applyReplacements(appContext, text)
                            parts.add(TranscriptSegment(startMs = relStart, endMs = relEnd, text = cleaned, words = emptyList()))
                            if (shown.isNotEmpty()) shown.append("\n")
                            shown.append(cleaned)
                            onPartial(shown.toString())
                        }
                    }
                } finally {
                    pcm.close()
                }
                onProgress(100 * (index + 1) / chunkCount)
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            onMetrics(
                TranscriptionMetrics(
                    audioDurationMs = totalMs,
                    decodeMs = waitedMs,
                    inferenceMs = elapsedMs - waitedMs,
                    totalMs = elapsedMs
                )
            )
            if (parts.isEmpty()) {
                return emptyList()
            }
            return finishSegments(parts).rebasedToOriginal(range)
        } finally {
            upcoming?.cancel(true)
            executor.shutdownNow()
        }
    }

    override fun releaseModel() {
    }

    override fun capabilities(): TranscriberCapabilities {
        val capabilities = TranscriberCapabilities()
        capabilities.contractVersion = TranscriptionEngine.CONTRACT_VERSION
        capabilities.engineId = ENGINE_ID
        capabilities.engineVersion = ENGINE_VERSION
        capabilities.streaming = true
        return capabilities
    }

    private fun chunkPayload(samples: java.nio.ByteBuffer, start: Int, count: Int): ByteArray {
        if (transport is OpenAiTransport) {
            try {
                val aac = AacEncoder.encodeAdts(samples, start, count)
                if (aac.isNotEmpty()) {
                    return aac
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Pemampatan AAC gagal, kirim WAV: ${e.message}", e)
            }
        }
        return WavWriter.encode(samples, count, SAMPLE_RATE, start)
    }

    private fun segments(transcript: Transcript, audioDurationMs: Long): List<TranscriptSegment> {
        val text = transcript.text.trim()
        val words = transcript.words.map { word ->
            TranscriptWord(
                word.startMs,
                word.endMs,
                Dictionary.applyReplacements(appContext, word.word)
            )
        }
        val rawSegment = TranscriptSegment(
            startMs = words.firstOrNull()?.startMs ?: 0L,
            endMs = words.lastOrNull()?.endMs ?: audioDurationMs,
            text = Dictionary.applyReplacements(appContext, text),
            words = words
        )
        return finishSegments(listOf(rawSegment))
    }

    private companion object {
        const val TAG = "EndpointEngine"

        const val SAMPLE_RATE = 16000

        const val CHUNK_SECONDS = 600

        const val ENGINE_ID = "openai-compatible-endpoint"
        const val ENGINE_VERSION = "1"
    }
}

class EndpointException(message: String) : RuntimeException(message)
package org.scrib.transcriber

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.opentranscribe.api.ErrorType
import org.opentranscribe.api.ITranscriptionCallback
import org.opentranscribe.api.StreamRequest
import org.opentranscribe.api.TranscriberCapabilities
import org.opentranscribe.api.TranscriptionRequest

class EndpointTranscriptionEngine(
    private val appContext: Context,
    private val settings: EndpointSettings
) : TranscriptionEngine {

    fun matches(other: EndpointSettings): Boolean =
        other.apiKey == settings.apiKey && other.model == settings.model &&
            other.provider == settings.provider && other.normalizedBaseUrl == settings.normalizedBaseUrl

    private val transport: EndpointTransport get() = settings.transport

    private val target: String
        get() = "${settings.provider} ${settings.host} model=${settings.model}"

    override fun transcribe(
        audio: ParcelFileDescriptor,
        request: TranscriptionRequest?,
        callback: ITranscriptionCallback,
        cancellation: CancellationToken
    ) {
        try {
            val range = request.rangeOrNull()
            val segments = transcribeToSegments(
                audio,
                request?.languageHint,
                cancellation,
                onPartial = { partial ->
                    try {
                        callback.onTranscriptionProgress(partial)
                    } catch (ignore: Exception) {
                    }
                },
                range = range
            ).filterOverlapping(range)
            callback.emitSegments(segments)
            callback.onTranscriptionResult(segments.format(TranscriptFormat.TXT))
        } catch (e: CancelledException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.CANCELLED))
        } catch (e: ModelNotAvailableException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.MODEL_NOT_AVAILABLE, e.message))
        } catch (e: DecodeException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.DECODE_FAILED, e.message))
        } catch (e: Throwable) {
            callback.onTranscriptionError(transcriptionError(ErrorType.UNEXPECTED, e.message))
        }
    }

    override fun openStream(request: StreamRequest?, callback: ITranscriptionCallback): AudioStream {
        val language = request?.languageHint?.takeIf { it.isNotEmpty() }
        return AudioStream(request, callback) { samples, sampleCount, _, prompt, _ ->
            val wav = WavWriter.encode(samples, sampleCount, SAMPLE_RATE)
            val transcript = try {
                transport.transcribe(settings, wav, language, prompt, null)
            } catch (e: Throwable) {
                Log.w(TAG, "Stream segment failed ($target): ${e.message}", e)
                throw e
            }
            TranscribedSegment(Dictionary.applyReplacements(appContext, transcript.text), language)
        }
    }

    override fun transcribeToSegments(
        audio: ParcelFileDescriptor,
        languageHint: String?,
        cancellation: CancellationToken,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit,
        onMetrics: (TranscriptionMetrics) -> Unit,
        range: AudioRange?
    ): List<TranscriptSegment> {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            if (cancellation.isCancelled) {
                throw CancelledException()
            }
            if (range == null) {
                val direct = DirectJob.tryRun(settings, audio, null, languageHint, cancellation, onProgress, onPartial)
                if (direct != null) {
                    return direct
                }
            }
            val rangeStartMs = range?.startMs?.coerceAtLeast(0L) ?: 0L
            val knownEndMs = range?.endMs ?: AudioDecoder.probeDurationMs(audio)
            if (knownEndMs != null && knownEndMs - rangeStartMs > 0L) {
                return transcribeChunked(
                    audio, rangeStartMs, knownEndMs, languageHint, cancellation,
                    onProgress, onPartial, onMetrics, range, startedAt
                )
            }
            val pcm = try {
                AudioDecoder.decodeToPcm16kMono(audio, cancellation, appContext.cacheDir, range)
            } catch (e: CancelledException) {
                throw e
            } catch (e: Throwable) {
                throw DecodeException(e.message ?: "Cannot decode the audio")
            }
            try {
                if (cancellation.isCancelled) {
                    throw CancelledException()
                }
                if (pcm.sampleCount == 0) {
                    throw DecodeException("No audio decoded")
                }

                val audioDurationMs = pcm.sampleCount.toLong() * 1000L / SAMPLE_RATE
                val decodeMs = SystemClock.elapsedRealtime() - startedAt
                onMetrics(TranscriptionMetrics(audioDurationMs = audioDurationMs, decodeMs = decodeMs))
                onProgress(0)

                val chunkSamples = CHUNK_SECONDS * SAMPLE_RATE
                val chunkCount = (pcm.sampleCount + chunkSamples - 1) / chunkSamples
                val parts = ArrayList<TranscriptSegment>()
                val shown = StringBuilder()
                for (index in 0 until chunkCount) {
                    if (cancellation.isCancelled) {
                        throw CancelledException()
                    }
                    val start = index * chunkSamples
                    val count = minOf(chunkSamples, pcm.sampleCount - start)
                    val wav = try {
                        chunkPayload(pcm.samples, start, count)
                    } catch (e: IllegalArgumentException) {
                        throw DecodeException(e.message ?: "Recording is too long")
                    }
                    val transcript = try {
                        transport.transcribe(settings, wav, languageHint, null, cancellation)
                    } catch (e: CancelledException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "Request failed ($target, chunk $index/$chunkCount): ${e.message}", e)
                        throw e
                    }
                    val text = transcript.text.trim()
                    if (text.isNotEmpty()) {
                        val startMs = start.toLong() * 1000L / SAMPLE_RATE
                        val endMs = (start + count).toLong() * 1000L / SAMPLE_RATE
                        val cleaned = Dictionary.applyReplacements(appContext, text)
                        parts.add(TranscriptSegment(startMs = startMs, endMs = endMs, text = cleaned, words = emptyList()))
                        if (shown.isNotEmpty()) shown.append("\n")
                        shown.append(cleaned)
                        onPartial(shown.toString())
                    }
                    onProgress(10 + 90 * (index + 1) / chunkCount)
                }
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                onMetrics(
                    TranscriptionMetrics(
                        audioDurationMs = audioDurationMs,
                        decodeMs = decodeMs,
                        inferenceMs = elapsedMs - decodeMs,
                        totalMs = elapsedMs
                    )
                )
                if (parts.isEmpty()) {
                    return emptyList()
                }
                return finishSegments(parts).rebasedToOriginal(range)
            } finally {
                pcm.close()
            }
        } finally {
            try {
                audio.close()
            } catch (ignore: Exception) {
            }
        }
    }

    private fun transcribeChunked(
        audio: ParcelFileDescriptor,
        startMs: Long,
        endMs: Long,
        languageHint: String?,
        cancellation: CancellationToken,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit,
        onMetrics: (TranscriptionMetrics) -> Unit,
        range: AudioRange?,
        startedAt: Long
    ): List<TranscriptSegment> {
        val totalMs = endMs - startMs
        val chunkMs = CHUNK_SECONDS * 1000L
        val chunkCount = ((totalMs + chunkMs - 1) / chunkMs).toInt()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        var upcoming: java.util.concurrent.Future<DecodedAudio>? = null
        fun decodeChunk(index: Int): java.util.concurrent.Future<DecodedAudio> {
            val from = startMs + index * chunkMs
            val to = minOf(endMs, from + chunkMs)
            return executor.submit(
                java.util.concurrent.Callable<DecodedAudio> {
                    AudioDecoder.decodeToPcm16kMono(audio, cancellation, appContext.cacheDir, AudioRange(from, to))
                }
            )
        }
        val parts = ArrayList<TranscriptSegment>()
        val shown = StringBuilder()
        var waitedMs = 0L
        try {
            onMetrics(TranscriptionMetrics(audioDurationMs = totalMs, decodeMs = 0L))
            onProgress(0)
            upcoming = decodeChunk(0)
            for (index in 0 until chunkCount) {
                if (cancellation.isCancelled) {
                    throw CancelledException()
                }
                val waitStart = SystemClock.elapsedRealtime()
                val pcm = try {
                    upcoming!!.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    val cause = e.cause
                    if (cause is CancelledException) {
                        throw cause
                    }
                    throw DecodeException(cause?.message ?: "Cannot decode the audio")
                }
                waitedMs += SystemClock.elapsedRealtime() - waitStart
                upcoming = if (index + 1 < chunkCount) decodeChunk(index + 1) else null
                try {
                    if (pcm.sampleCount > 0) {
                        val payload = try {
                            chunkPayload(pcm.samples, 0, pcm.sampleCount)
                        } catch (e: IllegalArgumentException) {
                            throw DecodeException(e.message ?: "Recording is too long")
                        }
                        val transcript = try {
                            transport.transcribe(settings, payload, languageHint, null, cancellation)
                        } catch (e: CancelledException) {
                            throw e
                        } catch (e: Throwable) {
                            Log.w(TAG, "Request failed (" + target + ", chunk " + index + "/" + chunkCount + "): " + e.message, e)
                            throw e
                        }
                        val text = transcript.text.trim()
                        if (text.isNotEmpty()) {
                            val relStart = index * chunkMs
                            val relEnd = relStart + pcm.sampleCount.toLong() * 1000L / SAMPLE_RATE
                            val cleaned = Dictionary.applyReplacements(appContext, text)
                            parts.add(TranscriptSegment(startMs = relStart, endMs = relEnd, text = cleaned, words = emptyList()))
                            if (shown.isNotEmpty()) shown.append("\n")
                            shown.append(cleaned)
                            onPartial(shown.toString())
                        }
                    }
                } finally {
                    pcm.close()
                }
                onProgress(100 * (index + 1) / chunkCount)
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            onMetrics(
                TranscriptionMetrics(
                    audioDurationMs = totalMs,
                    decodeMs = waitedMs,
                    inferenceMs = elapsedMs - waitedMs,
                    totalMs = elapsedMs
                )
            )
            if (parts.isEmpty()) {
                return emptyList()
            }
            return finishSegments(parts).rebasedToOriginal(range)
        } finally {
            upcoming?.cancel(true)
            executor.shutdownNow()
        }
    }

    override fun releaseModel() {
    }

    override fun capabilities(): TranscriberCapabilities {
        val capabilities = TranscriberCapabilities()
        capabilities.contractVersion = TranscriptionEngine.CONTRACT_VERSION
        capabilities.engineId = ENGINE_ID
        capabilities.engineVersion = ENGINE_VERSION
        capabilities.streaming = true
        return capabilities
    }

    private fun chunkPayload(samples: java.nio.ByteBuffer, start: Int, count: Int): ByteArray {
        if (transport is OpenAiTransport) {
            try {
                val aac = AacEncoder.encodeAdts(samples, start, count)
                if (aac.isNotEmpty()) {
                    return aac
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Pemampatan AAC gagal, kirim WAV: ${e.message}", e)
            }
        }
        return WavWriter.encode(samples, count, SAMPLE_RATE, start)
    }

    private fun segments(transcript: Transcript, audioDurationMs: Long): List<TranscriptSegment> {
        val text = transcript.text.trim()
        val words = transcript.words.map { word ->
            TranscriptWord(
                word.startMs,
                word.endMs,
                Dictionary.applyReplacements(appContext, word.word)
            )
        }
        val rawSegment = TranscriptSegment(
            startMs = words.firstOrNull()?.startMs ?: 0L,
            endMs = words.lastOrNull()?.endMs ?: audioDurationMs,
            text = Dictionary.applyReplacements(appContext, text),
            words = words
        )
        return finishSegments(listOf(rawSegment))
    }

    private companion object {
        const val TAG = "EndpointEngine"

        const val SAMPLE_RATE = 16000

        const val CHUNK_SECONDS = 600

        const val ENGINE_ID = "openai-compatible-endpoint"
        const val ENGINE_VERSION = "1"
    }
}

class EndpointException(message: String) : RuntimeException(message)
package org.scrib.transcriber

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.opentranscribe.api.ErrorType
import org.opentranscribe.api.ITranscriptionCallback
import org.opentranscribe.api.StreamRequest
import org.opentranscribe.api.TranscriberCapabilities
import org.opentranscribe.api.TranscriptionRequest

class EndpointTranscriptionEngine(
    private val appContext: Context,
    private val settings: EndpointSettings
) : TranscriptionEngine {

    fun matches(other: EndpointSettings): Boolean =
        other.apiKey == settings.apiKey && other.model == settings.model &&
            other.provider == settings.provider && other.normalizedBaseUrl == settings.normalizedBaseUrl

    private val transport: EndpointTransport get() = settings.transport

    private val target: String
        get() = "${settings.provider} ${settings.host} model=${settings.model}"

    override fun transcribe(
        audio: ParcelFileDescriptor,
        request: TranscriptionRequest?,
        callback: ITranscriptionCallback,
        cancellation: CancellationToken
    ) {
        try {
            val range = request.rangeOrNull()
            val segments = transcribeToSegments(
                audio,
                request?.languageHint,
                cancellation,
                onPartial = { partial ->
                    try {
                        callback.onTranscriptionProgress(partial)
                    } catch (ignore: Exception) {
                    }
                },
                range = range
            ).filterOverlapping(range)
            callback.emitSegments(segments)
            callback.onTranscriptionResult(segments.format(TranscriptFormat.TXT))
        } catch (e: CancelledException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.CANCELLED))
        } catch (e: ModelNotAvailableException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.MODEL_NOT_AVAILABLE, e.message))
        } catch (e: DecodeException) {
            callback.onTranscriptionError(transcriptionError(ErrorType.DECODE_FAILED, e.message))
        } catch (e: Throwable) {
            callback.onTranscriptionError(transcriptionError(ErrorType.UNEXPECTED, e.message))
        }
    }

    override fun openStream(request: StreamRequest?, callback: ITranscriptionCallback): AudioStream {
        val language = request?.languageHint?.takeIf { it.isNotEmpty() }
        return AudioStream(request, callback) { samples, sampleCount, _, prompt, _ ->
            val wav = WavWriter.encode(samples, sampleCount, SAMPLE_RATE)
            val transcript = try {
                transport.transcribe(settings, wav, language, prompt, null)
            } catch (e: Throwable) {
                Log.w(TAG, "Stream segment failed ($target): ${e.message}", e)
                throw e
            }
            TranscribedSegment(Dictionary.applyReplacements(appContext, transcript.text), language)
        }
    }

    override fun transcribeToSegments(
        audio: ParcelFileDescriptor,
        languageHint: String?,
        cancellation: CancellationToken,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit,
        onMetrics: (TranscriptionMetrics) -> Unit,
        range: AudioRange?
    ): List<TranscriptSegment> {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            if (cancellation.isCancelled) {
                throw CancelledException()
            }
            val rangeStartMs = range?.startMs?.coerceAtLeast(0L) ?: 0L
            val knownEndMs = range?.endMs ?: AudioDecoder.probeDurationMs(audio)
            if (knownEndMs != null && knownEndMs - rangeStartMs > 0L) {
                return transcribeChunked(
                    audio, rangeStartMs, knownEndMs, languageHint, cancellation,
                    onProgress, onPartial, onMetrics, range, startedAt
                )
            }
            val pcm = try {
                AudioDecoder.decodeToPcm16kMono(audio, cancellation, appContext.cacheDir, range)
            } catch (e: CancelledException) {
                throw e
            } catch (e: Throwable) {
                throw DecodeException(e.message ?: "Cannot decode the audio")
            }
            try {
                if (cancellation.isCancelled) {
                    throw CancelledException()
                }
                if (pcm.sampleCount == 0) {
                    throw DecodeException("No audio decoded")
                }

                val audioDurationMs = pcm.sampleCount.toLong() * 1000L / SAMPLE_RATE
                val decodeMs = SystemClock.elapsedRealtime() - startedAt
                onMetrics(TranscriptionMetrics(audioDurationMs = audioDurationMs, decodeMs = decodeMs))
                onProgress(0)

                val chunkSamples = CHUNK_SECONDS * SAMPLE_RATE
                val chunkCount = (pcm.sampleCount + chunkSamples - 1) / chunkSamples
                val parts = ArrayList<TranscriptSegment>()
                val shown = StringBuilder()
                for (index in 0 until chunkCount) {
                    if (cancellation.isCancelled) {
                        throw CancelledException()
                    }
                    val start = index * chunkSamples
                    val count = minOf(chunkSamples, pcm.sampleCount - start)
                    val wav = try {
                        chunkPayload(pcm.samples, start, count)
                    } catch (e: IllegalArgumentException) {
                        throw DecodeException(e.message ?: "Recording is too long")
                    }
                    val transcript = try {
                        transport.transcribe(settings, wav, languageHint, null, cancellation)
                    } catch (e: CancelledException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "Request failed ($target, chunk $index/$chunkCount): ${e.message}", e)
                        throw e
                    }
                    val text = transcript.text.trim()
                    if (text.isNotEmpty()) {
                        val startMs = start.toLong() * 1000L / SAMPLE_RATE
                        val endMs = (start + count).toLong() * 1000L / SAMPLE_RATE
                        val cleaned = Dictionary.applyReplacements(appContext, text)
                        parts.add(TranscriptSegment(startMs = startMs, endMs = endMs, text = cleaned, words = emptyList()))
                        if (shown.isNotEmpty()) shown.append("\n")
                        shown.append(cleaned)
                        onPartial(shown.toString())
                    }
                    onProgress(10 + 90 * (index + 1) / chunkCount)
                }
                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                onMetrics(
                    TranscriptionMetrics(
                        audioDurationMs = audioDurationMs,
                        decodeMs = decodeMs,
                        inferenceMs = elapsedMs - decodeMs,
                        totalMs = elapsedMs
                    )
                )
                if (parts.isEmpty()) {
                    return emptyList()
                }
                return finishSegments(parts).rebasedToOriginal(range)
            } finally {
                pcm.close()
            }
        } finally {
            try {
                audio.close()
            } catch (ignore: Exception) {
            }
        }
    }

    private fun transcribeChunked(
        audio: ParcelFileDescriptor,
        startMs: Long,
        endMs: Long,
        languageHint: String?,
        cancellation: CancellationToken,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit,
        onMetrics: (TranscriptionMetrics) -> Unit,
        range: AudioRange?,
        startedAt: Long
    ): List<TranscriptSegment> {
        val totalMs = endMs - startMs
        val chunkMs = CHUNK_SECONDS * 1000L
        val chunkCount = ((totalMs + chunkMs - 1) / chunkMs).toInt()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        var upcoming: java.util.concurrent.Future<DecodedAudio>? = null
        fun decodeChunk(index: Int): java.util.concurrent.Future<DecodedAudio> {
            val from = startMs + index * chunkMs
            val to = minOf(endMs, from + chunkMs)
            return executor.submit(
                java.util.concurrent.Callable<DecodedAudio> {
                    AudioDecoder.decodeToPcm16kMono(audio, cancellation, appContext.cacheDir, AudioRange(from, to))
                }
            )
        }
        val parts = ArrayList<TranscriptSegment>()
        val shown = StringBuilder()
        var waitedMs = 0L
        try {
            onMetrics(TranscriptionMetrics(audioDurationMs = totalMs, decodeMs = 0L))
            onProgress(0)
            upcoming = decodeChunk(0)
            for (index in 0 until chunkCount) {
                if (cancellation.isCancelled) {
                    throw CancelledException()
                }
                val waitStart = SystemClock.elapsedRealtime()
                val pcm = try {
                    upcoming!!.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    val cause = e.cause
                    if (cause is CancelledException) {
                        throw cause
                    }
                    throw DecodeException(cause?.message ?: "Cannot decode the audio")
                }
                waitedMs += SystemClock.elapsedRealtime() - waitStart
                upcoming = if (index + 1 < chunkCount) decodeChunk(index + 1) else null
                try {
                    if (pcm.sampleCount > 0) {
                        val payload = try {
                            chunkPayload(pcm.samples, 0, pcm.sampleCount)
                        } catch (e: IllegalArgumentException) {
                            throw DecodeException(e.message ?: "Recording is too long")
                        }
                        val transcript = try {
                            transport.transcribe(settings, payload, languageHint, null, cancellation)
                        } catch (e: CancelledException) {
                            throw e
                        } catch (e: Throwable) {
                            Log.w(TAG, "Request failed (" + target + ", chunk " + index + "/" + chunkCount + "): " + e.message, e)
                            throw e
                        }
                        val text = transcript.text.trim()
                        if (text.isNotEmpty()) {
                            val relStart = index * chunkMs
                            val relEnd = relStart + pcm.sampleCount.toLong() * 1000L / SAMPLE_RATE
                            val cleaned = Dictionary.applyReplacements(appContext, text)
                            parts.add(TranscriptSegment(startMs = relStart, endMs = relEnd, text = cleaned, words = emptyList()))
                            if (shown.isNotEmpty()) shown.append("\n")
                            shown.append(cleaned)
                            onPartial(shown.toString())
                        }
                    }
                } finally {
                    pcm.close()
                }
                onProgress(100 * (index + 1) / chunkCount)
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            onMetrics(
                TranscriptionMetrics(
                    audioDurationMs = totalMs,
                    decodeMs = waitedMs,
                    inferenceMs = elapsedMs - waitedMs,
                    totalMs = elapsedMs
                )
            )
            if (parts.isEmpty()) {
                return emptyList()
            }
            return finishSegments(parts).rebasedToOriginal(range)
        } finally {
            upcoming?.cancel(true)
            executor.shutdownNow()
        }
    }

    override fun releaseModel() {
    }

    override fun capabilities(): TranscriberCapabilities {
        val capabilities = TranscriberCapabilities()
        capabilities.contractVersion = TranscriptionEngine.CONTRACT_VERSION
        capabilities.engineId = ENGINE_ID
        capabilities.engineVersion = ENGINE_VERSION
        capabilities.streaming = true
        return capabilities
    }

    private fun chunkPayload(samples: java.nio.ByteBuffer, start: Int, count: Int): ByteArray {
        if (transport is OpenAiTransport) {
            try {
                val aac = AacEncoder.encodeAdts(samples, start, count)
                if (aac.isNotEmpty()) {
                    return aac
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Pemampatan AAC gagal, kirim WAV: ${e.message}", e)
            }
        }
        return WavWriter.encode(samples, count, SAMPLE_RATE, start)
    }

    private fun segments(transcript: Transcript, audioDurationMs: Long): List<TranscriptSegment> {
        val text = transcript.text.trim()
        val words = transcript.words.map { word ->
            TranscriptWord(
                word.startMs,
                word.endMs,
                Dictionary.applyReplacements(appContext, word.word)
            )
        }
        val rawSegment = TranscriptSegment(
            startMs = words.firstOrNull()?.startMs ?: 0L,
            endMs = words.lastOrNull()?.endMs ?: audioDurationMs,
            text = Dictionary.applyReplacements(appContext, text),
            words = words
        )
        return finishSegments(listOf(rawSegment))
    }

    private companion object {
        const val TAG = "EndpointEngine"

        const val SAMPLE_RATE = 16000

        const val CHUNK_SECONDS = 600

        const val ENGINE_ID = "openai-compatible-endpoint"
        const val ENGINE_VERSION = "1"
    }
}

class EndpointException(message: String) : RuntimeException(message)
