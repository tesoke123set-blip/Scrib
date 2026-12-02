package org.scrib.transcriber

import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.FileInputStream
import java.io.IOException
import java.net.URLEncoder

/** Kirim file asli langsung ke PC; PC yang membaca, memotong dan menyalin. Mengembalikan null bila PC belum mendukung. */
object DirectJob {

    fun tryRun(
        settings: EndpointSettings,
        audio: ParcelFileDescriptor,
        fileName: String?,
        languageHint: String?,
        cancellation: CancellationToken,
        onProgress: (Int) -> Unit,
        onPartial: (String) -> Unit
    ): List<TranscriptSegment>? {
        val size = try { audio.statSize } catch (e: Throwable) { -1L }
        if (size <= 0L) return null
        val jobsUrl = settings.transcriptionsUrl.removeSuffix("/audio/transcriptions") + "/jobs"
        if (!supported(settings, jobsUrl)) return null

        val id = upload(settings, jobsUrl, audio, size, fileName, languageHint, cancellation, onProgress)
        val segments = ArrayList<TranscriptSegment>()
        var failures = 0
        while (true) {
            if (cancellation.isCancelled) throw CancelledException()
            Thread.sleep(2000)
            val json = try {
                val c = EndpointHttp.open("$jobsUrl/$id?dari=${segments.size}", settings.apiKey, 30_000)
                try {
                    val status = c.responseCode
                    val body = EndpointHttp.body(c, status)
                    if (status == 404) throw EndpointException("PC kehilangan pekerjaan ini. Mungkin server dimulai ulang. Coba kirim lagi.")
                    if (status !in 200..299) throw IOException("HTTP $status")
                    JSONObject(String(body))
                } finally {
                    c.disconnect()
                }
            } catch (e: EndpointException) {
                throw e
            } catch (e: Exception) {
                if (++failures > 60) throw EndpointException("Tidak bisa menghubungi PC: ${e.message}")
                continue
            }
            failures = 0
            val arr = json.optJSONArray("segments")
            for (i in 0 until (arr?.length() ?: 0)) {
                val s = arr!!.getJSONObject(i)
                val text = s.optString("text").trim()
                if (text.isNotEmpty()) {
                    segments.add(
                        TranscriptSegment(
                            (s.optDouble("start") * 1000).toLong(),
                            (s.optDouble("end") * 1000).toLong(),
                            text
                        )
                    )
                }
            }
            if (segments.isNotEmpty()) onPartial(segments.joinToString(" ") { it.text })
            when (json.optString("status")) {
                "decode" -> onProgress(20)
                "proses" -> onProgress(20 + json.optInt("percent") * 80 / 100)
                "gagal" -> throw EndpointException(json.optString("error").ifEmpty { "PC gagal memproses file ini." })
                "selesai" -> {
                    onProgress(100)
                    return fetchAll(settings, jobsUrl, id) ?: segments
                }
            }
        }
    }

    private fun fetchAll(settings: EndpointSettings, jobsUrl: String, id: String): List<TranscriptSegment>? = try {
        val c = EndpointHttp.open(jobsUrl + "/" + id + "?dari=0", settings.apiKey, 60_000)
        try {
            val status = c.responseCode
            val json = JSONObject(String(EndpointHttp.body(c, status)))
            val arr = json.optJSONArray("segments")
            val out = ArrayList<TranscriptSegment>()
            var last = 0
            for (i in 0 until (arr?.length() ?: 0)) {
                val s = arr!!.getJSONObject(i)
                val text = s.optString("text").trim()
                if (text.isEmpty()) continue
                val who = s.optInt("pembicara", 0)
                val turn = who != 0 && who != last
                if (who != 0) last = who
                out.add(
                    TranscriptSegment(
                        (s.optDouble("start") * 1000).toLong(),
                        (s.optDouble("end") * 1000).toLong(),
                        if (turn) "Pembicara " + who + ": " + text else text,
                        turn
                    )
                )
            }
            if (out.isEmpty()) null else out
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    private fun supported(settings: EndpointSettings, jobsUrl: String): Boolean = try {
        val c = EndpointHttp.open(jobsUrl, settings.apiKey, 15_000)
        try {
            val status = c.responseCode
            status in 200..299 && JSONObject(String(EndpointHttp.body(c, status))).optBoolean("jobs")
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        false
    }

    private fun upload(
        settings: EndpointSettings,
        jobsUrl: String,
        audio: ParcelFileDescriptor,
        size: Long,
        fileName: String?,
        languageHint: String?,
        cancellation: CancellationToken,
        onProgress: (Int) -> Unit
    ): String {
        val c = EndpointHttp.open(jobsUrl, settings.apiKey, 120_000)
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setRequestProperty("X-Nama", URLEncoder.encode(fileName ?: "rekaman.m4a", "UTF-8"))
            languageHint?.takeIf { it.isNotEmpty() }?.let { c.setRequestProperty("X-Bahasa", it) }
            c.setFixedLengthStreamingMode(size)
            val input = FileInputStream(audio.fileDescriptor)
            input.channel.position(0)
            val buffer = ByteArray(256 * 1024)
            var sent = 0L
            var lastPercent = -1
            c.outputStream.use { out ->
                while (sent < size) {
                    if (cancellation.isCancelled) throw CancelledException()
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), size - sent).toInt())
                    if (n <= 0) throw IOException("File terpotong saat dibaca")
                    out.write(buffer, 0, n)
                    sent += n
                    val p = (sent * 20 / size).toInt()
                    if (p != lastPercent) {
                        lastPercent = p
                        onProgress(p)
                    }
                }
                out.flush()
            }
            val status = c.responseCode
            val body = EndpointHttp.body(c, status)
            if (status !in 200..299) throw EndpointException(EndpointHttp.openAiErrors(body, status, jobsUrl))
            return EndpointHttp.json(body, jobsUrl).optString("id").ifEmpty {
                throw EndpointException("PC tidak memberi nomor pekerjaan")
            }
        } catch (e: CancelledException) {
            throw e
        } catch (e: EndpointException) {
            throw e
        } catch (e: IOException) {
            throw EndpointException("Gagal mengirim ke PC: ${e.message ?: "koneksi putus"}")
        } finally {
            c.disconnect()
        }
    }
}
