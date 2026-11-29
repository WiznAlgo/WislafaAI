package id.winatra.ai

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Menerima gambar lewat menu "Bagikan" di aplikasi lain: dibaca (OCR + label) lalu disimpan sebagai tangkapan. */
class ShareImageActivity : ComponentActivity() {

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = ArrayList<Uri>()
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (u != null) uris += u
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val l = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                if (l != null) uris += l
            }
        }
        if (uris.isEmpty()) {
            finish()
            return
        }
        Toast.makeText(this, "Wislafa AI membaca gambar…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            var ok = 0
            for (u in uris) {
                try {
                    val t = PhotoReader.read(applicationContext, u)
                    if (t.isNotBlank()) {
                        CaptureStore.add(applicationContext, t)
                        ok++
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            Toast.makeText(
                this@ShareImageActivity,
                if (ok > 0) "✅ $ok gambar dibaca. Tekan JAWAB di notifikasi." else "Tidak ada teks / objek terbaca",
                Toast.LENGTH_LONG
            ).show()
            ContextCompat.startForegroundService(
                this@ShareImageActivity, Intent(this@ShareImageActivity, AIForegroundService::class.java)
            )
            finish()
        }
    }
}
