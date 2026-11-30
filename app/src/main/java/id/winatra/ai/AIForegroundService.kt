package id.winatra.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Wislafa AI di latar belakang. Dua notifikasi:
 *
 *  1. KONTROL (foreground, senyap)  : tombol TANGKAP / JAWAB (n) / MATIKAN
 *       - TANGKAP : tangkap layar -> OCR -> simpan teksnya (bisa 2-3 kali untuk 1 soal)
 *       - JAWAB   : gabungkan semua tangkapan jadi 1 pertanyaan (deteksi soal + bacaan) lalu dijawab AI
 *  2. CHAT (gaya WhatsApp)          : kolom BALAS untuk bertanya; jawaban AI muncul sebagai pesan baru
 *  3. SCREENSHOT ZIP (senyap)       : tombol SS / ZIP (n) / HAPUS TERAKHIR. Screenshot murni PNG/JPG
 *       tanpa OCR dan tanpa AI; disimpan sementara sampai ZIP dibuat (lihat ShotStore).
 */
class AIForegroundService : Service() {

    private class Line(val fromUser: Boolean, var text: String, val time: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var capturing = false
    private var projectionPending = false
    private var shooting = false
    private var zipping = false
    private var overlay: ShotOverlay? = null
    private var status = "Siap."
    private var shotStatus = "Buka layar yang mau di-screenshot, lalu tekan SS."
    private val chat = ArrayList<Line>()
    @Volatile private var lastPush = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHAT_CHANNEL, "Jawaban Wislafa AI", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel(CONTROL_CHANNEL, "Kontrol Wislafa AI", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {           // dihidupkan ulang oleh sistem
            goForeground()
            if (chat.isEmpty()) greet()
            return START_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                stopEverything()
                return START_NOT_STICKY
            }
            ACTION_PROJECTION -> startProjection(intent)
            ACTION_CAPTURE -> { goForeground(); capture() }
            ACTION_ANSWER_CAPTURES -> { goForeground(); answerCaptures() }
            ACTION_RESET -> { goForeground(); reset() }
            ACTION_SHOT -> { goForeground(); shot(intent.getLongExtra(EXTRA_DELAY_MS, -1L)) }
            ACTION_ZIP -> { goForeground(); zip() }
            ACTION_SHOT_UNDO -> { goForeground(); shotUndo() }
            ACTION_SHOT_REFRESH -> goForeground()
            ACTION_ASK -> {
                goForeground()
                val q = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_REPLY)?.toString().orEmpty()
                ask(q)
            }
            else -> {
                goForeground()
                if (chat.isEmpty()) greet()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        overlay?.remove()
        overlay = null
        scope.cancel()
        ScreenGrabber.stop()
        LlmEngine.releaseIfIdle()   // bebaskan RAM model
        super.onDestroy()
    }

    private fun stopEverything() {
        overlay?.remove()
        overlay = null
        job?.cancel()
        ScreenGrabber.stop()
        getSystemService(NotificationManager::class.java).apply {
            cancel(NOTIF_CHAT_ID)
            cancel(NOTIF_SHOT_ID)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        refreshTile()
        stopSelf()
    }

    // ================================================================ tangkap layar

    private fun startProjection(intent: Intent) {
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)

        // Android 10+: service HARUS sudah foreground bertipe mediaProjection sebelum getMediaProjection
        projectionPending = true
        goForeground()

        val ok = try {
            data != null && ScreenGrabber.start(this, code, data) {
                // Dihentikan dari sistem (mis. user menekan "Berhenti berbagi")
                scope.launch {
                    status = "Tangkap layar berhenti. Tekan AKTIFKAN untuk memulai lagi."
                    goForeground()
                }
            }
        } catch (e: Exception) {
            status = "Gagal mengaktifkan tangkap layar: ${e.message}"
            false
        }
        projectionPending = false
        if (ok) status = "Tangkap layar aktif. Buka soal di layar, lalu tekan TANGKAP."
        else if (!status.startsWith("Gagal")) status = "Gagal mengaktifkan tangkap layar."
        goForeground()
        if (chat.isEmpty()) greet()
    }

    private fun capture() {
        if (!ScreenGrabber.active) {
            setStatus("Tangkap layar belum aktif. Tekan AKTIFKAN dulu.")
            return
        }
        if (capturing) return
        if (CaptureStore.count(this) >= CaptureStore.MAX) {
            setStatus("Tangkapan penuh (${CaptureStore.MAX}). Tekan JAWAB atau RESET.")
            return
        }
        capturing = true
        scope.launch {
            try {
                // Jangan ubah notifikasi sebelum menangkap: teksnya akan ikut terbaca OCR
                // Tutup panel notifikasi (efektif di Android 11 ke bawah; tile menutup panel sendiri)
                runCatching { sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)) }
                delay(CAPTURE_DELAY_MS)
                val bmp = withContext(Dispatchers.Default) { ScreenGrabber.grab() }
                if (bmp == null) {
                    setStatus("Belum ada gambar layar. Coba tekan TANGKAP lagi.")
                    return@launch
                }
                val raw = try { Ocr.read(bmp) } finally { bmp.recycle() }
                val text = QuestionDetector.stripOwnUi(raw)
                if (text.isBlank()) {
                    setStatus(
                        if (raw.isBlank()) "Tidak ada teks terbaca. Layar kosong atau aplikasinya memblokir tangkap layar."
                        else "Yang terbaca hanya notifikasi Wislafa. Tutup panel notifikasi lalu TANGKAP lagi, atau pakai tile."
                    )
                    return@launch
                }
                val n = CaptureStore.add(this@AIForegroundService, text)
                val words = text.split(Regex("\\s+")).size
                setStatus("Tangkapan $n tersimpan ($words kata). Tangkap lagi atau tekan JAWAB.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("OCR gagal: ${e.message}")
            } finally {
                capturing = false
            }
        }
    }

    private fun answerCaptures() {
        if (job?.isActive == true) {
            setStatus("Masih memproses jawaban sebelumnya…")
            return
        }
        val caps = CaptureStore.all(this)
        if (caps.isEmpty()) {
            setStatus("Belum ada tangkapan. Tekan TANGKAP dulu.")
            return
        }
        val parsed = QuestionDetector.parse(caps)
        val shown = "📸 ${caps.size} tangkapan • ${parsed.summary}"
        addLine(true, shown)

        // Soal transformasi geometri dikerjakan kalkulator (pasti benar, tanpa AI); sisanya ke AI
        val solved = ArrayList<String>()
        val remaining = ArrayList<QuestionItem>()
        if (parsed.items.isEmpty()) {
            // Soal tanpa kata tanya (kalimat pernyataan): coba kalkulator pada seluruh teks
            MathSolver.solve(parsed.passage.joinToString(" "))?.let { solved += it.text }
        }
        parsed.items.forEachIndexed { i, item ->
            val sol = MathSolver.solve(item.text, item.options)
            if (sol != null) {
                val label = if (parsed.items.size == 1) "" else "Soal ${i + 1}:\n"
                solved += label + sol.text
            } else remaining += item
        }
        val prefix = if (solved.isEmpty()) "" else solved.joinToString("\n\n") + "\n\n"

        if (solved.isNotEmpty() && remaining.isEmpty()) {
            val ai = addLine(false, prefix.trim())
            ai.text = prefix.trim()
            CaptureStore.clear(this)
            showChat(true)
            setStatus("Siap. Tangkapan dikosongkan.")
            return
        }

        val toAi = if (solved.isEmpty()) parsed else QuestionDetector.compose(parsed.passage, remaining)
        startAnswer(
            question = toAi.prompt,
            searchText = toAi.searchText,
            saveAs = shown,
            compact = true,
            prefix = prefix
        ) { CaptureStore.clear(this) }
    }

    // ================================================================ screenshot murni -> ZIP

    /** Ambil screenshot (PNG/JPG apa adanya) dan simpan sementara. Tanpa OCR, tanpa AI. */
    private fun shot(delayOverride: Long) {
        if (!ScreenGrabber.active) {
            setShotStatus("Izin screenshot belum aktif. Tekan AKTIFKAN dulu.")
            return
        }
        if (shooting) return
        if (ShotStore.count(this) >= ShotStore.MAX) {
            setShotStatus("Penuh (${ShotStore.MAX}). Tekan ZIP untuk menggabungkan.")
            return
        }
        shooting = true
        val delayMs = if (delayOverride >= 0) delayOverride else Settings(this).shotDelayMs.toLong()
        scope.launch {
            try {
                // Jangan ubah notifikasi sebelum menangkap: supaya tidak ikut masuk ke gambar
                overlay?.hideForCapture()
                runCatching { sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)) }
                delay(delayMs)
                val bmp = withContext(Dispatchers.Default) { ScreenGrabber.grab() }
                overlay?.restore()   // layar sudah terambil, tombol boleh muncul lagi
                if (bmp == null) {
                    setShotStatus("Belum ada gambar layar. Coba tekan SS lagi.")
                    return@launch
                }
                val n = try {
                    withContext(Dispatchers.IO) { ShotStore.add(this@AIForegroundService, bmp) }
                } finally {
                    bmp.recycle()
                }
                setShotStatus("📷 Screenshot ke-$n tersimpan. Lanjut SS atau tekan ZIP.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setShotStatus("Gagal menyimpan screenshot: ${e.message}")
            } finally {
                overlay?.restore()
                shooting = false
            }
        }
    }

    /** Gabungkan semua screenshot sementara jadi 1 ZIP di folder yang diatur di app. */
    private fun zip() {
        if (zipping) return
        val n = ShotStore.count(this)
        if (n == 0) {
            setShotStatus("Belum ada screenshot. Tekan SS dulu.")
            return
        }
        zipping = true
        setShotStatus("Membuat ZIP dari $n gambar…")
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { ShotStore.zipAll(this@AIForegroundService) }
                setShotStatus("✅ ZIP jadi: ${r.where}\n${r.count} gambar • ${ShotStore.mb(r.bytes)}")
                Toast.makeText(this@AIForegroundService, "ZIP tersimpan: ${r.where}", Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setShotStatus("Gagal membuat ZIP: ${e.message}")
            } finally {
                zipping = false
                updateShotNotif()
            }
        }
    }

    /** Batalkan screenshot terakhir (kalau salah ambil). */
    private fun shotUndo() {
        val left = ShotStore.removeLast(this)
        setShotStatus(if (left < 0) "Tidak ada screenshot untuk dihapus." else "Screenshot terakhir dihapus. Sisa $left.")
    }

    // ================================================================ chat gaya WhatsApp

    private fun ask(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) {          // tetap perbarui notifikasi supaya indikator "mengirim" hilang
            showChat(false)
            return
        }
        job?.cancel()
        addLine(true, q)
        startAnswer(question = q, searchText = q, saveAs = null, compact = false)
    }

    private fun startAnswer(
        question: String,
        searchText: String,
        saveAs: String?,
        compact: Boolean,
        prefix: String = "",
        onSuccess: (() -> Unit)? = null
    ) {
        val ai = addLine(false, "⏳ Berpikir…")
        showChat(false)
        setStatus("Memproses…")
        // Jaga CPU tetap hidup selama model berpikir (layar boleh mati)
        val wl = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wislafa:answer")
        wl.setReferenceCounted(false)
        wl.acquire(5 * 60 * 1000L)
        job = scope.launch {
            try {
                val reply = Responder.answer(
                    applicationContext, question,
                    { partial ->
                        // callback datang dari thread lain; Android membatasi frekuensi update notifikasi
                        val now = System.currentTimeMillis()
                        if (now - lastPush > 700) {
                            lastPush = now
                            scope.launch { ai.text = prefix + partial; showChat(false) }
                        }
                    },
                    searchText, saveAs, compact
                )
                ai.text = prefix + reply
                showChat(true)          // bunyi / heads-up saat jawaban sudah jadi
                onSuccess?.invoke()
                setStatus("Siap.")
            } catch (e: CancellationException) {
                chat.remove(ai)
                showChat(false)
                throw e
            } catch (e: Exception) {
                ai.text = "Error: ${e.message}"
                showChat(true)
                setStatus("Siap.")
            } finally {
                runCatching { if (wl.isHeld) wl.release() }
            }
        }
    }

    private fun greet() {
        addLine(false, "Halo! Balas notifikasi ini untuk bertanya.\nUntuk soal di layar: TANGKAP (boleh beberapa kali), lalu JAWAB.")
        showChat(false)
    }

    private fun reset() {
        job?.cancel()
        CaptureStore.clear(this)
        chat.clear()
        status = "Direset. Tangkapan dikosongkan."
        greet()
        updateControl()
    }

    private fun addLine(fromUser: Boolean, text: String): Line {
        val l = Line(fromUser, text, System.currentTimeMillis())
        chat += l
        while (chat.size > 8) chat.removeAt(0)
        return l
    }

    // ================================================================ notifikasi

    private fun foregroundType(): Int {
        var t = 0
        if (Build.VERSION.SDK_INT >= 34) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (Build.VERSION.SDK_INT >= 29 && (projectionPending || ScreenGrabber.active)) {
            t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        return t
    }

    private fun goForeground() {
        ServiceCompat.startForeground(this, NOTIF_ID, buildControl(), foregroundType())
        updateShotNotif()
        updateOverlay()
        refreshTile()
    }

    private fun refreshTile() {
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, CaptureTileService::class.java))
        }
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, ShotTileService::class.java))
        }
    }

    private fun setStatus(s: String) {
        status = s
        updateControl()
    }

    private fun updateControl() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildControl())
        updateShotNotif()
        refreshTile()
    }

    private fun setShotStatus(s: String) {
        shotStatus = s
        updateShotNotif()
        refreshTile()
    }

    /** Tampilkan / sembunyikan tombol melayang sesuai pengaturan dan izin. */
    private fun updateOverlay() {
        val want = Settings(this).shotOverlay && android.provider.Settings.canDrawOverlays(this)
        if (!want) {
            overlay?.remove()
            overlay = null
            return
        }
        val o = overlay ?: ShotOverlay(
            this,
            onShot = { onOverlayShot() },
            onZip = { zip() },
            onUndo = { shotUndo() },
            onClose = { closeOverlay() }
        ).also { overlay = it }
        try {
            o.show(ShotStore.count(this), zipping)
        } catch (e: Exception) {
            overlay = null
            shotStatus = "Tombol melayang gagal tampil: ${e.message}"
        }
    }

    private fun onOverlayShot() {
        if (!ScreenGrabber.active) {
            // Belum ada izin tangkap layar: minta dulu (boleh dari overlay karena app punya izin tampil di atas)
            startActivity(
                Intent(this, ScreenCaptureActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(ScreenCaptureActivity.EXTRA_MODE, ScreenCaptureActivity.MODE_SHOT)
            )
            return
        }
        shot(350)   // jeda singkat: cukup supaya tombol melayang hilang dari layar sebelum diambil
    }

    private fun closeOverlay() {
        Settings(this).shotOverlay = false
        overlay?.remove()
        overlay = null
    }

    private fun updateShotNotif() {
        overlay?.refresh(ShotStore.count(this), zipping)
        val nm = getSystemService(NotificationManager::class.java)
        if (Settings(this).shotNotif) nm.notify(NOTIF_SHOT_ID, buildShot()) else nm.cancel(NOTIF_SHOT_ID)
    }

    private fun showChat(alert: Boolean) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_CHAT_ID, buildChat(alert))
    }

    private fun servicePi(code: Int, action: String): PendingIntent = PendingIntent.getService(
        this, code,
        Intent(this, AIForegroundService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun openAppPi(): PendingIntent = PendingIntent.getActivity(
        this, 17, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildControl(): Notification {
        val active = ScreenGrabber.active
        val n = CaptureStore.count(this)

        val captureAction = if (active) {
            NotificationCompat.Action.Builder(0, "TANGKAP", servicePi(11, ACTION_CAPTURE)).build()
        } else {
            val pi = PendingIntent.getActivity(
                this, 12,
                Intent(this, ScreenCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            NotificationCompat.Action.Builder(0, "AKTIFKAN", pi).build()
        }

        val body = "$status\nTangkapan tersimpan: $n"
        return NotificationCompat.Builder(this, CONTROL_CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(if (active) "Wislafa AI • tangkap layar aktif" else "Wislafa AI")
            .setContentText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppPi())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(captureAction)
            .addAction(0, "JAWAB ($n)", servicePi(13, ACTION_ANSWER_CAPTURES))
            .addAction(0, "MATIKAN", servicePi(14, ACTION_STOP))
            .build()
    }

    /** Notifikasi ketiga (maks. 3 tombol per notifikasi): SS / ZIP (n) / HAPUS TERAKHIR. */
    private fun buildShot(): Notification {
        val active = ScreenGrabber.active
        val n = ShotStore.count(this)

        val first = if (active) {
            NotificationCompat.Action.Builder(0, "SS", servicePi(31, ACTION_SHOT)).build()
        } else {
            val pi = PendingIntent.getActivity(
                this, 34,
                Intent(this, ScreenCaptureActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(ScreenCaptureActivity.EXTRA_MODE, ScreenCaptureActivity.MODE_SHOT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            NotificationCompat.Action.Builder(0, "AKTIFKAN", pi).build()
        }

        return NotificationCompat.Builder(this, CONTROL_CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Screenshot ZIP • $n tersimpan")
            .setContentText(shotStatus)
            .setStyle(NotificationCompat.BigTextStyle().bigText(shotStatus))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppPi())
            .addAction(first)
            .addAction(0, "ZIP ($n)", servicePi(32, ACTION_ZIP))
            .addAction(0, "HAPUS TERAKHIR", servicePi(33, ACTION_SHOT_UNDO))
            .build()
    }

    private fun buildChat(alert: Boolean): Notification {
        val me = Person.Builder().setName("Kamu").build()
        val ai = Person.Builder().setName("Wislafa AI").build()
        val style = NotificationCompat.MessagingStyle(me)
        chat.forEach { style.addMessage(it.text.take(3000), it.time, if (it.fromUser) me else ai) }

        val replyPi = PendingIntent.getService(
            this, 16,
            Intent(this, AIForegroundService::class.java).setAction(ACTION_ASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE   // wajib utk RemoteInput
        )
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_notif, "Balas", replyPi)
            .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Tanya Wislafa…").build())
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(false)
            .build()

        return NotificationCompat.Builder(this, CHAT_CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSilent(!alert)
            .setOngoing(true)
            .setContentIntent(openAppPi())
            .addAction(replyAction)
            .addAction(0, "RESET", servicePi(15, ACTION_RESET))
            .build()
    }

    companion object {
        const val CHAT_CHANNEL = "winatra_ai"          // id lama dipertahankan
        const val CONTROL_CHANNEL = "wislafa_control"
        const val NOTIF_ID = 1001
        const val NOTIF_CHAT_ID = 1002
        const val NOTIF_SHOT_ID = 1003
        const val CAPTURE_DELAY_MS = 1500L

        const val ACTION_ASK = "id.winatra.ai.ACTION_ASK"
        const val ACTION_STOP = "id.winatra.ai.ACTION_STOP"
        const val ACTION_CAPTURE = "id.winatra.ai.ACTION_CAPTURE"
        const val ACTION_ANSWER_CAPTURES = "id.winatra.ai.ACTION_ANSWER_CAPTURES"
        const val ACTION_RESET = "id.winatra.ai.ACTION_RESET"
        const val ACTION_PROJECTION = "id.winatra.ai.ACTION_PROJECTION"
        const val ACTION_SHOT = "id.winatra.ai.ACTION_SHOT"
        const val ACTION_ZIP = "id.winatra.ai.ACTION_ZIP"
        const val ACTION_SHOT_UNDO = "id.winatra.ai.ACTION_SHOT_UNDO"
        const val ACTION_SHOT_REFRESH = "id.winatra.ai.ACTION_SHOT_REFRESH"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "projection_data"
        const val KEY_REPLY = "key_reply"

        /** True selama service hidup (dipakai UI untuk memutuskan perlu menyegarkan notifikasi atau tidak). */
        @Volatile var running = false
    }
}
