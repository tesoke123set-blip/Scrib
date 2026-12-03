package org.scrib.transcriber

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val NtBlue = Color(0xFF0047BA)
private val NtBlue2 = Color(0xFF0060DF)
private val NtInk = Color(0xFF262729)
private val NtSoft = Color(0xFFEEF4FC)
private val NtSky = Color(0xFF7FB0F5)
private val NtPale = Color(0xFFBFD7F6)
private val NtMuted = Color(0xFF6B7280)
private val NtGood = Color(0xFF0F8A5F)
private val NtBad = Color(0xFFC62828)

private val NtHeaderBrush = Brush.verticalGradient(listOf(NtBlue, NtBlue2))
private val NtFullBrush = Brush.verticalGradient(listOf(NtBlue, NtBlue2, NtSky))

// Inter, shipped inside the app as two base64 text assets so every phone shows the same letters.
// Any failure falls back to the system sans-serif, never to a serif face.
internal object NotulaFont {

    @Volatile private var cached: FontFamily? = null

    @OptIn(ExperimentalTextApi::class)
    fun load(context: Context): FontFamily {
        cached?.let { return it }
        val family = runCatching {
            val app = context.applicationContext
            val file = File(app.cacheDir, "inter.ttf")
            if (!file.exists() || file.length() < 500_000L) {
                val a = app.assets.open("inter_1.txt").bufferedReader().use { it.readText() }
                val b = app.assets.open("inter_2.txt").bufferedReader().use { it.readText() }
                val joined = (a + b).filter { !it.isWhitespace() }
                file.writeBytes(Base64.decode(joined, Base64.DEFAULT))
            }
            FontFamily(
                Font(file, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
                Font(file, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500)))
            )
        }.getOrDefault(FontFamily.SansSerif)
        cached = family
        return family
    }
}

@Composable
internal fun NotulaApp(
    state: ScribUiState,
    endpointPlugin: EndpointPlugin?,
    onEndpointChanged: () -> Unit,
    transcription: TranscribeUi?,
    onRecord: () -> Unit,
    onPickFile: () -> Unit,
    onOpenEntry: (TranscriptHistory.Entry) -> Unit,
    onDeleteEntry: (String) -> Unit,
    onCancelTranscription: () -> Unit,
    onDismissTranscription: () -> Unit,
    onSaveTranscript: (Uri) -> Unit
) {
    val context = LocalContext.current
    val family by produceState<FontFamily>(FontFamily.SansSerif) {
        value = withContext(Dispatchers.IO) { NotulaFont.load(context) }
    }
    val prefs = remember { context.getSharedPreferences("notula_ui", Context.MODE_PRIVATE) }
    var tutorialDone by remember { mutableStateOf(prefs.getBoolean("tutorial_done", false)) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var showConnect by rememberSaveable { mutableStateOf(false) }
    var mintaUlang by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    var viewing by remember { mutableStateOf<TranscriptHistory.Entry?>(null) }
    val ready = remember(state, refresh) { endpointPlugin?.isActive(context) == true }

    BackHandler(showHelp || showConnect || mintaUlang || viewing != null) {
        showHelp = false
        mintaUlang = false
        showConnect = false
        viewing = null
    }

    ProvideTextStyle(TextStyle(fontFamily = family, color = NtInk)) {
        Box(Modifier.fillMaxSize().background(NtSoft)) {
            when {
                !tutorialDone -> NtTutorial(onDone = {
                    prefs.edit().putBoolean("tutorial_done", true).apply()
                    tutorialDone = true
                })
                showHelp -> NtTutorial(onDone = { showHelp = false })
                mintaUlang -> NtDaftar(
                    onChanged = {
                        mintaUlang = false
                        refresh += 1
                        onEndpointChanged()
                    },
                    onManual = {
                        mintaUlang = false
                        showConnect = true
                    }
                )
                !ready && !showConnect -> NtDaftar(
                    onChanged = {
                        refresh += 1
                        onEndpointChanged()
                    },
                    onManual = { showConnect = true }
                )
                !ready || showConnect -> NtConnect(
                    endpointPlugin = endpointPlugin,
                    ready = ready,
                    onChanged = {
                        refresh += 1
                        onEndpointChanged()
                    },
                    onBack = { showConnect = false }
                )
                transcription != null -> NtProgress(
                    t = transcription,
                    onCancel = onCancelTranscription,
                    onClose = onDismissTranscription,
                    onSave = onSaveTranscript
                )
                viewing != null -> NtDetail(
                    entry = viewing!!,
                    onBack = { viewing = null },
                    onDelete = { id ->
                        onDeleteEntry(id)
                        viewing = null
                    }
                )
                else -> NtHome(
                    state = state,
                    endpointPlugin = endpointPlugin,
                    refresh = refresh,
                    onRecord = onRecord,
                    onPickFile = onPickFile,
                    onOpenEntry = { viewing = it },
                    onHelp = { showHelp = true },
                    onChangePc = { showConnect = true },
                    onMintaUlang = { hapusKunci ->
                        if (hapusKunci) NotulaAkses.lupaKunci(context)
                        mintaUlang = true
                    }
                )
            }
        }
    }
}

@Composable
private fun NtButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    solid: Boolean = true,
    onDark: Boolean = false
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        solid && onDark -> NtPale
        solid -> NtBlue
        else -> Color.Transparent
    }
    val fg = when {
        solid && onDark -> NtBlue
        solid -> Color.White
        onDark -> Color.White
        else -> NtBlue
    }
    val edge = if (solid) Modifier else Modifier.border(1.dp, if (onDark) Color.White else NtBlue, shape)
    Box(
        modifier.clip(shape).background(bg).then(edge).clickable(onClick = onClick).padding(vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = fg, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun NtWave(modifier: Modifier = Modifier, color: Color = Color.White) {
    val heights = listOf(14, 28, 44, 60, 44, 28, 14)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        heights.forEach { h ->
            Box(Modifier.width(6.dp).height(h.dp).clip(RoundedCornerShape(3.dp)).background(color))
        }
    }
}

private class NtPage(val title: String, val body: String)

private val NtPages = listOf(
    NtPage("Rekam atau pilih file", "Ketuk mikrofon untuk merekam rapat, atau pilih rekaman yang sudah ada di HP."),
    NtPage("Tunggu sampai selesai", "Rekaman dikirim ke PC kamu dan ditulis di sana. Pastikan PC menyala, dan biarkan aplikasi tetap terbuka untuk rekaman 1 jam lebih."),
    NtPage("Salin hasilnya", "Setelah selesai, salin, bagikan, atau simpan teksnya.")
)

@Composable
private fun NtTutorial(onDone: () -> Unit) {
    val pager = rememberPagerState(pageCount = { NtPages.size })
    val scope = rememberCoroutineScope()
    val last = pager.currentPage == NtPages.size - 1
    Column(Modifier.fillMaxSize().background(NtFullBrush).statusBarsPadding().navigationBarsPadding().padding(20.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Text(
                "Lewati", color = Color.White, fontSize = 14.sp,
                modifier = Modifier.clickable(onClick = onDone).padding(8.dp)
            )
        }
        HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth()) { page ->
            Column(
                Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    Modifier.size(150.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center
                ) { NtWave() }
                Spacer(Modifier.height(28.dp))
                Text(NtPages[page].title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Text(
                    NtPages[page].body, color = Color.White.copy(alpha = 0.92f), fontSize = 16.sp,
                    lineHeight = 24.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 12.dp)
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) {
            for (i in 0 until NtPages.size) {
                val on = i == pager.currentPage
                Box(
                    Modifier.padding(horizontal = 3.dp).height(7.dp).width(if (on) 22.dp else 7.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (on) Color.White else Color.White.copy(alpha = 0.5f))
                )
            }
        }
        NtButton(
            text = if (last) "Mulai" else "Lanjut",
            onClick = {
                if (last) onDone() else scope.launch { pager.animateScrollToPage(pager.currentPage + 1) }
            },
            modifier = Modifier.fillMaxWidth(),
            onDark = true
        )
    }
}

@Composable
private fun NtConnect(
    endpointPlugin: EndpointPlugin?,
    ready: Boolean,
    onChanged: () -> Unit,
    onBack: () -> Unit
) {
    Column(
        Modifier.fillMaxSize().background(NtFullBrush).statusBarsPadding().navigationBarsPadding()
            .verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(24.dp))
        NtWave(color = Color.White)
        Spacer(Modifier.height(12.dp))
        Text("Notula", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        Text("Hubungkan ke PC kamu", color = Color.White.copy(alpha = 0.92f), fontSize = 16.sp)
        Spacer(Modifier.height(24.dp))
        NtScanButton(onConnected = onChanged, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(10.dp))
        Text("atau isi sendiri", color = Color.White.copy(alpha = 0.92f), fontSize = 13.sp)
        Spacer(Modifier.height(10.dp))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White).padding(16.dp)
        ) {
            if (endpointPlugin != null) {
                endpointPlugin.SettingsBlocks(onChanged = onChanged)
            } else {
                Text("Fitur PC tidak tersedia di versi ini.", fontSize = 14.sp)
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            "Isi alamat dan kata sandi dari program Notula di PC kamu. Cukup sekali, lalu tersimpan.",
            color = Color.White.copy(alpha = 0.92f), fontSize = 13.sp, lineHeight = 19.sp, textAlign = TextAlign.Center
        )
        if (ready) {
            Spacer(Modifier.height(16.dp))
            NtButton("Kembali ke Beranda", onBack, Modifier.fillMaxWidth(), onDark = true)
        }
    }
}

@Composable
private fun NtHome(
    state: ScribUiState,
    endpointPlugin: EndpointPlugin?,
    refresh: Int,
    onRecord: () -> Unit,
    onPickFile: () -> Unit,
    onOpenEntry: (TranscriptHistory.Entry) -> Unit,
    onHelp: () -> Unit,
    onChangePc: () -> Unit,
    onMintaUlang: (Boolean) -> Unit
) {
    val context = LocalContext.current
    var retry by remember { mutableStateOf(0) }
    val online by produceState<Boolean?>(initialValue = null, refresh, retry) {
        value = null
        value = if (endpointPlugin == null) false else {
            var ok = runCatching { endpointPlugin.testConnection(context).isSuccess }.getOrDefault(false)
            if (!ok) {
                val saved = NotulaAkses.kunci(context)
                if (saved.isNotEmpty() && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { NotulaAkses.cek(saved) } == "aktif") {
                    saveConnectCode(context, "NOTULA|${NotulaAkses.ALAMAT}|$saved")
                    ok = runCatching { endpointPlugin.testConnection(context).isSuccess }.getOrDefault(false)
                }
            }
            ok
        }
    }
    val statusAkses by produceState("aktif", online) {
        value = if (online == false) {
            val k = NotulaAkses.kunci(context)
            if (k.isEmpty()) "baru" else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { NotulaAkses.cek(k) }
        } else "aktif"
    }
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Box(Modifier.fillMaxWidth().background(NtHeaderBrush)) {
                Column(Modifier.statusBarsPadding().padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 64.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Notula", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        val label = when (online) {
                            null -> "Memeriksa PC"
                            true -> "PC tersambung"
                            false -> "PC tidak terjangkau"
                        }
                        val dot = when (online) {
                            null -> NtPale
                            true -> Color(0xFF6EE7A0)
                            false -> Color(0xFFFFB4AB)
                        }
                        Row(
                            Modifier.clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.2f))
                                .clickable { retry += 1 }.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
                            Spacer(Modifier.width(7.dp))
                            Text(label, color = Color.White, fontSize = 13.sp)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Spacer(Modifier.height(8.dp))
                    val namaPengguna = NotulaAkses.nama(context)
                    Text(
                        if (namaPengguna.isNotBlank()) salamWaktu() + ", " + namaPengguna else salamWaktu(),
                        color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.2f))
                            .clickable { retry += 1 }.padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text("Sambungkan ulang", color = Color.White, fontSize = 13.sp)
                    }
                    if (statusAkses == "diputus" || statusAkses == "tidak_dikenal" || statusAkses == "baru" || statusAkses == "menunggu") {
                        val menunggu = statusAkses == "menunggu"
                        Spacer(Modifier.height(12.dp))
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White).padding(14.dp)) {
                            Text(
                                if (menunggu) "Permintaan akses menunggu persetujuan admin." else "Akses kamu sudah dicabut oleh admin.",
                                color = NtInk, fontSize = 14.sp, fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (menunggu) "Buka status permintaan untuk melihat perkembangannya."
                                else "Kirim permintaan baru dengan username kamu, lalu tunggu admin menyetujui.",
                                color = Color(0xFF5B5E63), fontSize = 13.sp, lineHeight = 18.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            NtButton(
                                if (menunggu) "Lihat status" else "Minta akses lagi",
                                onClick = { onMintaUlang(!menunggu) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
            Row(
                Modifier.offset(y = (-44).dp).padding(horizontal = 16.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp)).background(Color.White).clickable(onClick = onRecord).padding(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(56.dp).clip(CircleShape).background(NtBlue), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_tab_mic), contentDescription = null, tint = Color.White, modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("Rekam rapat", fontSize = 17.sp, fontWeight = FontWeight.Medium)
                    Text("Ketuk untuk mulai merekam", fontSize = 13.sp, color = NtMuted)
                }
            }
            Row(
                Modifier.offset(y = (-34).dp).padding(horizontal = 16.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp)).background(Color.White).clickable(onClick = onPickFile).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(painterResource(R.drawable.ic_tab_graphic_eq), contentDescription = null, tint = NtBlue, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(12.dp))
                Text("Pilih file audio", fontSize = 16.sp, modifier = Modifier.weight(1f))
            }
            Text(
                "Rekaman terakhir", fontSize = 13.sp, color = NtMuted,
                modifier = Modifier.offset(y = (-22).dp).padding(horizontal = 20.dp)
            )
            Column(Modifier.offset(y = (-14).dp).padding(horizontal = 16.dp).fillMaxWidth()) {
                if (state.history.isEmpty()) {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White).padding(18.dp)) {
                        Text("Belum ada rekaman", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(4.dp))
                        Text("Ketuk mikrofon untuk mulai, atau pilih file audio.", fontSize = 13.sp, color = NtMuted, lineHeight = 19.sp)
                    }
                } else {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White)) {
                        state.history.take(6).forEachIndexed { i, entry ->
                            Column(
                                Modifier.fillMaxWidth().clickable { onOpenEntry(entry) }.padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    entry.title ?: entry.fileName, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                Text(dateFormat.format(Date(entry.savedAtMs)), fontSize = 12.sp, color = NtMuted)
                            }
                            if (i < minOf(state.history.size, 6) - 1) {
                                Box(Modifier.fillMaxWidth().height(1.dp).background(NtSoft))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(28.dp))
            }
        }
        NtBottomBar(onRecord = onRecord, onHelp = onHelp)
    }
}

@Composable
private fun NtBottomBar(onRecord: () -> Unit, onHelp: () -> Unit) {
    Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(Color.White).padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(painterResource(R.drawable.ic_tab_home), contentDescription = null, tint = NtBlue, modifier = Modifier.size(24.dp))
                Text("Beranda", fontSize = 12.sp, color = NtBlue, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.weight(1f))
            Column(
                Modifier.weight(1f).clickable(onClick = onHelp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(painterResource(R.drawable.ic_info), contentDescription = null, tint = NtMuted, modifier = Modifier.size(24.dp))
                Text("Bantuan", fontSize = 12.sp, color = NtMuted)
            }
        }
        Box(
            Modifier.align(Alignment.TopCenter).offset(y = (-26).dp).size(60.dp).clip(CircleShape)
                .background(NtSoft).padding(5.dp).clip(CircleShape).background(NtBlue2).clickable(onClick = onRecord),
            contentAlignment = Alignment.Center
        ) {
            Icon(painterResource(R.drawable.ic_tab_mic), contentDescription = "Rekam", tint = Color.White, modifier = Modifier.size(28.dp))
        }
    }
}

@Composable
private fun NtProgress(
    t: TranscribeUi,
    onCancel: () -> Unit,
    onClose: () -> Unit,
    onSave: (Uri) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val baseName = t.fileName.substringBeforeLast('.').ifBlank { "transkrip" }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) onSave(uri)
    }
    val finished = !t.running && t.error == null
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().background(NtHeaderBrush)) {
            Column(Modifier.statusBarsPadding().padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 44.dp)) {
                Text(
                    if (t.error != null) "Gagal" else if (finished) "Selesai" else "Sedang diproses",
                    color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Medium
                )
                Text(
                    t.fileName, color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
        Column(
            Modifier.weight(1f).offset(y = (-30).dp).padding(horizontal = 16.dp).verticalScroll(rememberScrollState())
        ) {
            if (t.error != null) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White).padding(18.dp)) {
                    Text("Tidak berhasil", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = NtBad)
                    Spacer(Modifier.height(6.dp))
                    Text(t.error, fontSize = 14.sp, lineHeight = 21.sp)
                    Spacer(Modifier.height(8.dp))
                    Text("Pastikan PC menyala dan program Notula di PC berjalan, lalu coba lagi.", fontSize = 13.sp, color = NtMuted, lineHeight = 19.sp)
                }
            } else if (t.running) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(Modifier.size(140.dp), contentAlignment = Alignment.Center) {
                        if (t.percent < 0) {
                            CircularProgressIndicator(color = NtBlue, modifier = Modifier.size(100.dp))
                        } else {
                            val p = t.percent.coerceIn(0, 100)
                            Canvas(Modifier.size(140.dp)) {
                                val stroke = 14.dp.toPx()
                                val inset = stroke / 2f
                                val box = Size(size.width - stroke, size.height - stroke)
                                drawArc(NtPale, 0f, 360f, false, Offset(inset, inset), box, style = Stroke(stroke))
                                drawArc(NtBlue, -90f, 360f * p / 100f, false, Offset(inset, inset), box, style = Stroke(stroke, cap = StrokeCap.Round))
                            }
                            Text(p.toString() + "%", fontSize = 30.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (t.percent < 0) "Menyiapkan audio di HP" else if (t.etaMs != null) "Sisa sekitar " + remaining(context, t.etaMs) else "Sedang ditulis",
                        fontSize = 14.sp, color = NtMuted
                    )
                }
                Spacer(Modifier.height(12.dp))
                val stepOneDone = t.percent >= 0 || t.audioPrepared
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White)) {
                    NtStep("Audio disiapkan di HP", if (stepOneDone) 2 else 1)
                    Box(Modifier.fillMaxWidth().height(1.dp).background(NtSoft))
                    NtStep("Dikirim ke PC dan ditulis", if (stepOneDone) 1 else 0)
                    Box(Modifier.fillMaxWidth().height(1.dp).background(NtSoft))
                    NtStep("Selesai", 0)
                }
                if (t.text.isNotBlank()) {
                    Spacer(Modifier.height(12.dp))
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White).padding(16.dp)) {
                        Text("Teks sementara", fontSize = 12.sp, color = NtMuted)
                        Spacer(Modifier.height(6.dp))
                        Text(t.text.takeLast(400), fontSize = 14.sp, lineHeight = 21.sp, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "Biarkan aplikasi tetap terbuka. Rekaman panjang butuh beberapa menit.",
                    fontSize = 12.sp, color = NtMuted, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
                )
            } else {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White).padding(18.dp)) {
                    Text(
                        if (t.formatted.isBlank()) "Tidak ada ucapan yang terdeteksi." else t.formatted,
                        fontSize = 16.sp, lineHeight = 26.sp
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (t.running) {
                if (t.text.isNotBlank()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NtButton("Salin teks sementara", { clipboard.setText(AnnotatedString(t.formatted)) }, Modifier.weight(1f), solid = false)
                    }
                    Spacer(Modifier.height(8.dp))
                }
                NtButton("Batalkan", onCancel, Modifier.fillMaxWidth(), solid = false)
            } else if (finished && t.formatted.isNotBlank()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NtButton("Salin", { clipboard.setText(AnnotatedString(t.formatted)) }, Modifier.weight(1f))
                    NtButton("Bagikan", {
                        val send = Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, t.formatted)
                            .putExtra(Intent.EXTRA_SUBJECT, baseName)
                        context.startActivity(Intent.createChooser(send, null))
                    }, Modifier.weight(1f), solid = false)
                    NtButton("Simpan", { saveLauncher.launch(baseName + ".txt") }, Modifier.weight(1f), solid = false)
                }
                Spacer(Modifier.height(8.dp))
                NtButton("Selesai", onClose, Modifier.fillMaxWidth(), solid = false)
            } else {
                NtButton("Tutup", onClose, Modifier.fillMaxWidth())
            }
        }
    }
}

// state: 0 waiting, 1 in progress, 2 done
@Composable
private fun NtStep(label: String, state: Int) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(20.dp).clip(CircleShape).background(
                when (state) {
                    2 -> NtGood
                    1 -> NtBlue
                    else -> NtSoft
                }
            ),
            contentAlignment = Alignment.Center
        ) {
            if (state == 2) Box(Modifier.size(8.dp).clip(CircleShape).background(Color.White))
        }
        Spacer(Modifier.width(12.dp))
        Text(
            label, fontSize = 15.sp,
            color = if (state == 0) NtMuted else NtInk,
            fontWeight = if (state == 1) FontWeight.Medium else FontWeight.Normal
        )
    }
}
