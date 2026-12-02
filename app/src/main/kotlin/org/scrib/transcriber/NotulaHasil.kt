package org.scrib.transcriber

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

    /** Minta PC membuat file Word dari teks risalah (termasuk hasil editan). */
    fun docx(context: Context, text: String, judul: String): Result<ByteArray> = runCatching {
        val conn = URL(NotulaAkses.ALAMAT + "/docx").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer " + kunci(context))
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(JSONObject().put("text", text).put("judul", judul).toString().toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                throw IllegalStateException(pesan(err, "PC gagal membuat file Word"))
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun pesan(body: String, cadangan: String): String =
        runCatching { JSONObject(body).getJSONObject("error").getString("message") }.getOrDefault(cadangan)

    fun ambilNama(context: Context): Result<String> = runCatching {
        val (code, body) = req("/nama", kunci(context), "GET", null)
        if (code !in 200..299) throw IllegalStateException(pesan(body, "Gagal membaca daftar nama"))
        JSONObject(body).optString("text")
    }

    fun simpanNama(context: Context, text: String): Result<Unit> = runCatching {
        val (code, body) = req("/nama", kunci(context), "POST", JSONObject().put("text", text).toString())
        if (code !in 200..299) throw IllegalStateException(pesan(body, "Gagal menyimpan daftar nama"))
    }

    fun ringkas(context: Context, text: String, info: JSONObject?, mode: String? = null, onStatus: (String) -> Unit): Result<String> = runCatching {
        val key = kunci(context)
        val kirim = JSONObject().put("text", text)
        if (info != null) kirim.put("info", info)
        if (mode != null) kirim.put("mode", mode)
        val (code, body) = req("/ringkas", key, "POST", kirim.toString())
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
internal fun NtDaftarNama(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isi by remember { mutableStateOf("") }
    var muat by remember { mutableStateOf(true) }
    var simpan by remember { mutableStateOf(false) }
    var galat by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val h = withContext(Dispatchers.IO) { NotulaRingkas.ambilNama(context) }
        h.onSuccess { isi = it }.onFailure { galat = it.message ?: "Gagal memuat daftar nama." }
        muat = false
    }
    AlertDialog(
        onDismissRequest = { if (!simpan) onClose() },
        title = { Text("Daftar nama") },
        text = {
            Column {
                Text(
                    "Satu orang per baris, dengan format: Nama lengkap | Jabatan | panggilan (boleh kosong). " +
                        "Dipakai PC untuk memperbaiki ejaan nama di transkrip dan risalah.",
                    fontSize = 12.sp, lineHeight = 17.sp
                )
                Spacer(Modifier.height(8.dp))
                if (muat || simpan) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Color(0xFF0047BA))
                if (galat.isNotEmpty()) Text(galat, fontSize = 12.sp, color = Color(0xFFB3261E))
                OutlinedTextField(
                    value = isi, onValueChange = { isi = it }, enabled = !muat && !simpan,
                    modifier = Modifier.fillMaxWidth().height(320.dp)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (muat || simpan) return@TextButton
                simpan = true
                galat = ""
                scope.launch {
                    val h = withContext(Dispatchers.IO) { NotulaRingkas.simpanNama(context, isi) }
                    simpan = false
                    h.onSuccess { onClose() }.onFailure { galat = it.message ?: "Gagal menyimpan." }
                }
            }) { Text("Simpan") }
        },
        dismissButton = { TextButton(onClick = { if (!simpan) onClose() }) { Text("Tutup") } }
    )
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
private fun NtField(label: String, value: String, satuBaris: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = satuBaris,
        maxLines = if (satuBaris) 1 else 4, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
    )
}

@Composable
private fun NtRisalahTeks(teks: String) {
    val h1 = remember { Regex("^\\d+\\.\\s.*") }
    val h2 = remember { Regex("^\\d+\\.\\d+\\s.*") }
    Column(Modifier.fillMaxWidth()) {
        teks.lines().forEach { mentah ->
            val g = mentah.trim()
            val kolom = g.split(" | ")
            when {
                g.isEmpty() -> Spacer(Modifier.height(4.dp))
                g.uppercase() == "RISALAH RAPAT" ->
                    Text(g, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1F3864))
                h2.matches(g) ->
                    Text(g, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Color(0xFF2F5496), modifier = Modifier.padding(top = 6.dp))
                h1.matches(g) ->
                    Text(g, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1F3864), modifier = Modifier.padding(top = 10.dp))
                g.startsWith("- ") -> Row(Modifier.padding(top = 2.dp)) {
                    Text("•  ", fontSize = 14.sp)
                    Text(g.removePrefix("- "), fontSize = 14.sp, lineHeight = 21.sp, modifier = Modifier.weight(1f))
                }
                kolom.size >= 4 && kolom[0].toIntOrNull() != null -> Column(
                    Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(10.dp)).background(Color.White).padding(10.dp)
                ) {
                    Text(kolom[0] + ". " + kolom[1], fontSize = 14.sp, lineHeight = 20.sp)
                    Text(
                        "Penanggung jawab: " + kolom[2] + "   Target: " + kolom[3],
                        fontSize = 12.sp, color = Color(0xFF5B6275), modifier = Modifier.padding(top = 3.dp)
                    )
                }
                kolom.size >= 4 && kolom[0].equals("No", ignoreCase = true) -> Unit
                else -> Text(g, fontSize = 14.sp, lineHeight = 21.sp, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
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
    val prefs = remember { context.getSharedPreferences("notula_info", Context.MODE_PRIVATE) }
    var formInfo by remember { mutableStateOf(false) }
    var fAgenda by remember(entry.id) { mutableStateOf("") }
    var fWaktu by remember(entry.id) { mutableStateOf("") }
    var fTempat by remember { mutableStateOf(prefs.getString("tempat", "") ?: "") }
    var fPimpinan by remember { mutableStateOf(prefs.getString("pimpinan", "") ?: "") }
    var fPemaparan by remember { mutableStateOf(prefs.getString("pemaparan", "") ?: "") }
    var fPeserta by remember { mutableStateOf(prefs.getString("peserta", "") ?: "") }
    val namaDasar = (entry.title ?: entry.fileName).substringBeforeLast('.')
        .replace(Regex("[^A-Za-z0-9_\\- ]"), "").trim().replace(' ', '_').ifEmpty { "Notula" }

    var mengisi by remember { mutableStateOf(false) }
    var disentuh by remember { mutableStateOf(false) }
    var infoForm by remember { mutableStateOf("") }
    val view = LocalView.current
    DisposableEffect(sibuk) {
        view.keepScreenOn = sibuk
        onDispose { view.keepScreenOn = false }
    }

    fun bukaForm() {
        formInfo = true
        disentuh = false
        infoForm = ""
        if (teks.trim().split(Regex("\\s+")).size < 20) return
        mengisi = true
        scope.launch {
            val hasil = withContext(Dispatchers.IO) { NotulaRingkas.ringkas(context, teks, null, "info") { } }
            mengisi = false
            hasil.onSuccess { mentah ->
                runCatching {
                    val j = JSONObject(mentah)
                    if (!disentuh) {
                        j.optString("agenda").takeIf { it.isNotBlank() }?.let { fAgenda = it }
                        j.optString("waktu").takeIf { it.isNotBlank() }?.let { fWaktu = it }
                        j.optString("tempat").takeIf { it.isNotBlank() }?.let { fTempat = it }
                        j.optString("pimpinan").takeIf { it.isNotBlank() }?.let { fPimpinan = it }
                        j.optString("pemaparan").takeIf { it.isNotBlank() }?.let { fPemaparan = it }
                        j.optString("peserta").takeIf { it.isNotBlank() }?.let { fPeserta = it }
                    }
                }
                infoForm = "Sudah terisi otomatis dari transkrip. Periksa lagi nama dan ejaannya, lalu perbaiki bila perlu."
            }.onFailure { infoForm = "Tidak bisa mengisi otomatis. Silakan isi sendiri." }
        }
    }

    fun mulaiRingkas() {
        prefs.edit().putString("tempat", fTempat).putString("pimpinan", fPimpinan)
            .putString("pemaparan", fPemaparan).putString("peserta", fPeserta).apply()
        val tanggal = SimpleDateFormat("EEEE, d MMMM yyyy", Locale("id", "ID")).format(Date(entry.savedAtMs))
        val infoRapat = JSONObject().put("agenda", fAgenda.trim()).put("tanggal", tanggal).put("waktu", fWaktu.trim())
            .put("tempat", fTempat.trim()).put("pimpinan", fPimpinan.trim())
            .put("pemaparan", fPemaparan.trim()).put("peserta", fPeserta.trim())
        sibuk = true
        info = ""
        scope.launch {
            val hasil = withContext(Dispatchers.IO) {
                NotulaRingkas.ringkas(context, teks, infoRapat) { s -> info = s }
            }
            sibuk = false
            hasil.onSuccess {
                ringkasan = it
                info = ""
                TranscriptHistory.updateRingkasan(context, entry.id, it)
            }.onFailure { info = it.message ?: "Ringkasan gagal dibuat." }
        }
    }

    val isi = if (ringkasan.isNotEmpty()) "RINGKASAN\n" + ringkasan + "\n\nTRANSKRIP\n" + teks else teks

    val simpanTxt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(isi.toByteArray(Charsets.UTF_8)) } != null }
                        .getOrDefault(false)
                }
                info = if (ok) "File TXT tersimpan." else "Gagal menyimpan file."
            }
        }
    }
    val simpanWord = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.wordprocessingml.document")
    ) { uri: Uri? ->
        if (uri != null) {
            info = "PC membuat file Word..."
            scope.launch {
                val hasil = withContext(Dispatchers.IO) {
                    NotulaRingkas.docx(context, ringkasan, namaDasar.replace('_', ' ')).mapCatching { bytes ->
                        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                            ?: throw IllegalStateException("Tidak bisa menulis file")
                    }
                }
                info = if (hasil.isSuccess) "File Word tersimpan." else (hasil.exceptionOrNull()?.message ?: "Gagal membuat file Word.")
            }
        }
    }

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
        if (sibuk || info.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(16.dp)).background(Color(0xFFFFF4D6)).padding(14.dp)) {
                Text(
                    if (sibuk) "Sedang membuat risalah" + (if (info.isNotEmpty()) ": " + info else "...") else info,
                    fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp
                )
                if (sibuk) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Color(0xFF0047BA), trackColor = Color.White)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Biarkan layar ini tetap terbuka sampai selesai (bisa beberapa menit). Yang bekerja adalah PC, jadi jangan keluar dari halaman ini.",
                        fontSize = 12.sp, lineHeight = 17.sp, color = Color(0xFF5B6275)
                    )
                }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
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
                        NtRisalahTeks(ringkasan)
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
                if (sibuk) "Sedang membuat risalah..." else if (ringkasan.isNotEmpty()) "Ringkas ulang" else "Ringkas rapat",
                onClick = { if (!sibuk) bukaForm() },
                modifier = Modifier.fillMaxWidth(), filled = true
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth()) {
                NtPill("Unduh TXT", onClick = { simpanTxt.launch(namaDasar + ".txt") }, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                NtPill("Unduh Word", onClick = {
                    if (ringkasan.isEmpty()) info = "Buat ringkasan dulu, baru bisa diunduh sebagai Word."
                    else simpanWord.launch("Risalah_" + namaDasar + ".docx")
                }, modifier = Modifier.weight(1f))
            }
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
    if (formInfo) {
        AlertDialog(
            onDismissRequest = { formInfo = false },
            title = { Text("Info rapat") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (mengisi) {
                        Text("Membaca transkrip untuk mengisi form...", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Color(0xFF0047BA))
                    } else {
                        Text(if (infoForm.isNotEmpty()) infoForm else "Dipakai untuk bagian atas risalah. Boleh dikosongkan.", fontSize = 13.sp, lineHeight = 18.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    NtField("Agenda", fAgenda, true) { fAgenda = it; disentuh = true }
                    NtField("Waktu (misal: 08.00 WITA s.d. selesai)", fWaktu, true) { fWaktu = it; disentuh = true }
                    NtField("Tempat", fTempat, true) { fTempat = it; disentuh = true }
                    NtField("Pimpinan rapat", fPimpinan, true) { fPimpinan = it; disentuh = true }
                    NtField("Pemaparan oleh", fPemaparan, true) { fPemaparan = it; disentuh = true }
                    NtField("Peserta", fPeserta, false) { fPeserta = it; disentuh = true }
                }
            },
            confirmButton = { TextButton(onClick = { formInfo = false; mulaiRingkas() }) { Text("Buat risalah") } },
            dismissButton = { TextButton(onClick = { formInfo = false }) { Text("Batal") } }
        )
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
