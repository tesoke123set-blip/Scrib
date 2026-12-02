package org.scrib.transcriber

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal fun salamWaktu(): String {
    val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
    return when {
        h in 4..10 -> "Selamat pagi"
        h in 11..14 -> "Selamat siang"
        h in 15..17 -> "Selamat sore"
        else -> "Selamat malam"
    }
}

object NotulaRingkas {
    private fun kunci(c: Context): String =
        c.applicationContext.getSharedPreferences("endpoint", Context.MODE_PRIVATE).getString("apiKey", "").orEmpty()

    private fun req(path: String, key: String, method: String, body: String?): Pair<Int, String> {
        val conn = URL(NotulaAkses.ALAMAT + path).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.requestMethod = method
            conn.setRequestProperty("Authorization", "Bearer " + key)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return code to (stream?.bufferedReader()?.readText().orEmpty())
        } finally {
            conn.disconnect()
        }
    }

    private fun pesan(body: String, cadangan: String): String =
        runCatching { JSONObject(body).getJSONObject("error").getString("message") }.getOrDefault(cadangan)

    fun ringkas(context: Context, text: String, onStatus: (String) -> Unit): Result<String> = runCatching {
        val key = kunci(context)
        val (code, body) = req("/ringkas", key, "POST", JSONObject().put("text", text).toString())
        if (code !in 200..299) throw IllegalStateException(pesan(body, "Gagal meminta ringkasan"))
        val id = JSONObject(body).getString("id")
        var gagal = 0
        while (true) {
            Thread.sleep(2500)
            val hasil = try {
                req("/jobs/" + id, key, "GET", null)
            } catch (e: Exception) {
                gagal += 1
                if (gagal > 40) throw e
                continue
            }
            if (hasil.first !in 200..299) throw IllegalStateException(pesan(hasil.second, "Gagal mengambil ringkasan"))
            val json = JSONObject(hasil.second)
            when (json.optString("status")) {
                "selesai" -> return@runCatching json.optString("ringkasan")
                "gagal" -> throw IllegalStateException(json.optString("error").ifEmpty { "Ringkasan gagal dibuat." })
                else -> onStatus(json.optString("ringkas_status"))
            }
        }
        ""
    }
}

@Composable
private fun NtPill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, filled: Boolean = false, danger: Boolean = false) {
    val bg = if (filled) Color(0xFF0047BA) else Color.White
    val fg = when {
        filled -> Color.White
        danger -> Color(0xFFB3261E)
        else -> Color(0xFF0047BA)
    }
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(bg).clickable(onClick = onClick).padding(vertical = 13.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun NtEditLink(onClick: () -> Unit) {
    Text(
        "Edit", color = Color(0xFF0047BA), fontSize = 14.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp)
    )
}

@Composable
internal fun NtDetail(entry: TranscriptHistory.Entry, onBack: () -> Unit, onDelete: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Selalu baca dari berkas supaya hasil edit dan ringkasan yang tersimpan muncul lagi saat dibuka ulang.
    val tersimpan = remember(entry.id) { TranscriptHistory.get(context, entry.id) ?: entry }
    var teks by remember(entry.id) { mutableStateOf(tersimpan.text) }
    var ringkasan by remember(entry.id) { mutableStateOf(tersimpan.ringkasan) }
    var sibuk by remember(entry.id) { mutableStateOf(false) }
    var info by remember(entry.id) { mutableStateOf("") }
    var tanya by remember { mutableStateOf(false) }
    // 0 = tidak mengedit, 1 = mengedit transkrip, 2 = mengedit ringkasan
    var mode by remember(entry.id) { mutableStateOf(0) }
    var draf by remember(entry.id) { mutableStateOf("") }
    val isi = if (ringkasan.isNotEmpty()) "RINGKASAN\n" + ringkasan + "\n\nTRANSKRIP\n" + teks else teks

    Column(Modifier.fillMaxSize().background(Color(0xFFF1F4FA)).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Kembali", color = Color(0xFF0047BA), fontSize = 15.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.clickable(onClick = onBack).padding(8.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                entry.title ?: entry.fileName, fontSize = 16.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, modifier = Modifier.weight(1f)
            )
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            if (sibuk || info.isNotEmpty()) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFFFFF4D6)).padding(14.dp)) {
                    Text(
                        if (sibuk) "Membuat ringkasan... " + info + " (bisa beberapa menit, PC yang bekerja)" else info,
                        fontSize = 13.sp, lineHeight = 19.sp
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
            if (ringkasan.isNotEmpty() || mode == 2) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFFE6EEFB)).padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Ringkasan rapat", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Color(0xFF0047BA),
                            modifier = Modifier.weight(1f)
                        )
                        if (mode == 0 && !sibuk) NtEditLink { draf = ringkasan; mode = 2 }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (mode == 2) {
                        OutlinedTextField(value = draf, onValueChange = { draf = it }, modifier = Modifier.fillMaxWidth())
                    } else {
                        Text(ringkasan, fontSize = 14.sp, lineHeight = 21.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.White).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Transkrip", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Color(0xFF262729),
                        modifier = Modifier.weight(1f)
                    )
                    if (mode == 0) NtEditLink { draf = teks; mode = 1 }
                }
                Spacer(Modifier.height(6.dp))
                if (mode == 1) {
                    OutlinedTextField(value = draf, onValueChange = { draf = it }, modifier = Modifier.fillMaxWidth())
                } else {
                    Text(teks, fontSize = 15.sp, lineHeight = 23.sp)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        if (mode != 0) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                NtPill("Batal", onClick = { mode = 0 }, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                NtPill("Simpan", onClick = {
                    if (mode == 1) {
                        if (draf.isNotBlank()) {
                            teks = draf.trim()
                            TranscriptHistory.updateText(context, entry.id, teks)
                            info = "Transkrip disimpan."
                        } else {
                            info = "Transkrip tidak boleh kosong."
                        }
                    } else {
                        ringkasan = draf.trim()
                        TranscriptHistory.updateRingkasan(context, entry.id, ringkasan)
                        info = "Ringkasan disimpan."
                    }
                    mode = 0
                }, modifier = Modifier.weight(1f), filled = true)
            }
        } else Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            NtPill(
                if (ringkasan.isNotEmpty()) "Ringkas ulang" else "Ringkas rapat",
                onClick = {
                    if (!sibuk) {
                        sibuk = true
                        info = ""
                        scope.launch {
                            val hasil = withContext(Dispatchers.IO) {
                                NotulaRingkas.ringkas(context, teks) { s -> info = s }
                            }
                            sibuk = false
                            hasil.onSuccess {
                                ringkasan = it
                                info = ""
                                TranscriptHistory.updateRingkasan(context, entry.id, it)
                            }.onFailure { info = it.message ?: "Ringkasan gagal dibuat." }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(), filled = true
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth()) {
                NtPill("Salin", onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Notula", isi))
                    info = "Sudah disalin."
                }, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                NtPill("Bagikan", onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, isi)
                    context.startActivity(Intent.createChooser(send, "Bagikan transkrip"))
                }, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                NtPill("Hapus", onClick = { tanya = true }, modifier = Modifier.weight(1f), danger = true)
            }
        }
    }
    if (tanya) {
        AlertDialog(
            onDismissRequest = { tanya = false },
            title = { Text("Hapus transkrip ini?") },
            text = { Text("Transkrip ini dihapus dari HP dan tidak bisa dikembalikan.") },
            confirmButton = { TextButton(onClick = { tanya = false; onDelete(entry.id) }) { Text("Hapus", color = Color(0xFFB3261E)) } },
            dismissButton = { TextButton(onClick = { tanya = false }) { Text("Batal") } }
        )
    }
}
