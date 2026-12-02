package org.scrib.transcriber

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/** Kode dari PC berbentuk NOTULA|alamat|kata sandi. */
internal fun saveConnectCode(context: Context, raw: String): Boolean {
    val parts = raw.trim().split("|")
    if (parts.size != 3 || parts[0] != "NOTULA" || parts[1].isBlank() || parts[2].isBlank()) return false
    context.applicationContext.getSharedPreferences("endpoint", Context.MODE_PRIVATE).edit()
        .putString("baseUrl", parts[1])
        .putString("apiKey", parts[2])
        .putString("model", "whisper-1")
        .putString("name", "")
        .putString("provider", "OPENAI")
        .putBoolean("active", true)
        .apply()
    return true
}

@Composable
internal fun NtScanButton(onConnected: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var message by remember { mutableStateOf("") }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White)
                .clickable {
                    message = ""
                    GmsBarcodeScanning.getClient(context).startScan()
                        .addOnSuccessListener { code ->
                            if (saveConnectCode(context, code.rawValue.orEmpty())) {
                                onConnected()
                            } else {
                                message = "Kode ini bukan dari Notula di PC kamu."
                            }
                        }
                        .addOnFailureListener {
                            message = "Kamera tidak bisa dibuka. Isi manual di bawah."
                        }
                }
                .padding(vertical = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("Scan QR dari PC", color = Color(0xFF0047BA), fontSize = 16.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(10.dp))
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.18f))
                .clickable {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    if (saveConnectCode(context, text)) {
                        message = ""
                        onConnected()
                    } else {
                        message = "Belum ada kode Notula yang disalin. Salin kodenya dulu."
                    }
                }
                .padding(vertical = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("Tempel kode", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
        }
        if (message.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(message, color = Color.White, fontSize = 13.sp)
        }
    }
}
