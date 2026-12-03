package org.scrib.transcriber

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object NotulaAkses {
    const val ALAMAT = "https://desktop-crqvmrg.tailf4abe6.ts.net/v1"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("notula_akses", Context.MODE_PRIVATE)

    fun nama(c: Context): String = prefs(c).getString("nama", "").orEmpty()
    fun kunci(c: Context): String = prefs(c).getString("kunci", "").orEmpty()
    fun simpan(c: Context, nama: String, kunci: String) {
        prefs(c).edit().putString("nama", nama).putString("kunci", kunci).apply()
    }
    fun lupaKunci(c: Context) {
        prefs(c).edit().remove("kunci").apply()
    }

    private fun baca(conn: HttpURLConnection): Pair<Int, String> {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return code to (stream?.bufferedReader()?.readText().orEmpty())
    }

    fun daftar(nama: String): Result<String> = runCatching {
        val conn = URL(ALAMAT + "/daftar").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(JSONObject().put("nama", nama).toString().toByteArray()) }
            val (code, text) = baca(conn)
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrNull()
                throw IllegalStateException(msg ?: "Gagal mengirim permintaan (kode $code)")
            }
            JSONObject(text).getString("kunci")
        } finally {
            conn.disconnect()
        }
    }

    /** aktif, menunggu, diputus, tidak_dikenal, atau error (tidak bisa menghubungi PC). */
    fun cek(kunci: String): String = try {
        val conn = URL(ALAMAT + "/akses").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.setRequestProperty("Authorization", "Bearer $kunci")
            JSONObject(baca(conn).second).optString("status", "error")
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        "error"
    }
}

@Composable
internal fun NtDaftar(onChanged: () -> Unit, onManual: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var nama by remember { mutableStateOf(NotulaAkses.nama(context)) }
    var kunci by remember { mutableStateOf(NotulaAkses.kunci(context)) }
    var status by remember { mutableStateOf(if (kunci.isEmpty()) "baru" else "menunggu") }
    var pesan by remember { mutableStateOf("") }
    var sibuk by remember { mutableStateOf(false) }

    LaunchedEffect(kunci) {
        if (kunci.isEmpty()) return@LaunchedEffect
        while (true) {
            val s = withContext(Dispatchers.IO) { NotulaAkses.cek(kunci) }
            when (s) {
                "aktif" -> {
                    saveConnectCode(context, "NOTULA|${NotulaAkses.ALAMAT}|$kunci")
                    onChanged()
                    return@LaunchedEffect
                }
                "tidak_dikenal" -> {
                    NotulaAkses.lupaKunci(context)
                    kunci = ""
                    status = "ditolak"
                    return@LaunchedEffect
                }
                "diputus" -> status = "diputus"
                "error" -> status = "putus_jaringan"
                else -> status = "menunggu"
            }
            delay(3000)
        }
    }

    Column(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0047BA), Color(0xFF0060DF))))
            .statusBarsPadding().navigationBarsPadding().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(48.dp))
        Text("Notula", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        Text("Catatan rapat otomatis", color = Color.White.copy(alpha = 0.92f), fontSize = 16.sp)
        Spacer(Modifier.height(32.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White).padding(20.dp)) {
            if (kunci.isEmpty()) {
                val judul = when (status) {
                    "ditolak" -> "Permintaan tidak disetujui"
                    else -> "Buat username"
                }
                Text(judul, color = Color(0xFF262729), fontSize = 18.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text(
                    if (status == "ditolak") "Admin belum menyetujui permintaanmu. Kamu bisa mengirim ulang atau hubungi admin."
                    else "Isi nama kamu, lalu minta akses. Admin akan menyetujui dulu.",
                    color = Color(0xFF5B5E63), fontSize = 14.sp, lineHeight = 20.sp
                )
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = nama,
                    onValueChange = { nama = it.take(30) },
                    label = { Text("Username") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (pesan.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(pesan, color = Color(0xFFB3261E), fontSize = 13.sp)
                }
                Spacer(Modifier.height(14.dp))
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .background(if (nama.trim().length >= 2 && !sibuk) Color(0xFF0047BA) else Color(0xFFB8C4DA))
                        .clickable(enabled = nama.trim().length >= 2 && !sibuk) {
                            sibuk = true
                            pesan = ""
                            scope.launch {
                                val hasil = withContext(Dispatchers.IO) { NotulaAkses.daftar(nama.trim()) }
                                sibuk = false
                                hasil.onSuccess {
                                    NotulaAkses.simpan(context, nama.trim(), it)
                                    status = "menunggu"
                                    kunci = it
                                }.onFailure {
                                    pesan = if (it is IllegalStateException) it.message.orEmpty()
                                    else "Tidak bisa menghubungi PC. Pastikan PC admin menyala dan internet HP aktif."
                                }
                            }
                        }
                        .padding(vertical = 15.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (sibuk) "Mengirim..." else "Minta akses", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                }
            } else {
                Text("Halo, $nama", color = Color(0xFF262729), fontSize = 18.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                Text(
                    when (status) {
                        "diputus" -> "Akses kamu sedang dimatikan oleh admin."
                        "putus_jaringan" -> "Belum bisa menghubungi PC admin. Coba lagi sebentar, aplikasi akan mencoba otomatis."
                        else -> "Permintaan akses sudah terkirim. Tunggu admin menyetujui. Halaman ini akan terbuka sendiri."
                    },
                    color = Color(0xFF5B5E63), fontSize = 14.sp, lineHeight = 20.sp
                )
                if (status == "diputus") {
                    Spacer(Modifier.height(14.dp))
                    Box(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF0047BA))
                            .clickable {
                                NotulaAkses.lupaKunci(context)
                                kunci = ""
                                status = "baru"
                                pesan = ""
                            }
                            .padding(vertical = 15.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Minta akses lagi", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Text(
            "Punya kode dari admin? Masukkan manual",
            color = Color.White, fontSize = 14.sp, textAlign = TextAlign.Center,
            modifier = Modifier.clickable { onManual() }.padding(8.dp)
        )
    }
}
