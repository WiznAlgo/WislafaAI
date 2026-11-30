package id.winatra.ai

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.AdapterView
import android.widget.ListView
import android.widget.Spinner
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var db: KnowledgeDb
    private lateinit var adapter: ChatAdapter
    private lateinit var pages: List<View>

    // chat
    private lateinit var rvChat: RecyclerView
    private lateinit var etInput: EditText
    private lateinit var btnSend: Button
    private var busy = false

    // knowledge
    private lateinit var tvKnowCount: TextView
    private lateinit var lvKnowledge: ListView
    private var knowledge: List<Knowledge> = emptyList()

    // model
    private lateinit var tvModelStatus: TextView
    private lateinit var etUrl: EditText
    private lateinit var btnDownload: Button
    private lateinit var btnPickFile: Button
    private lateinit var pbModel: ProgressBar
    private lateinit var tvProgress: TextView
    private var modelJob: Job? = null

    // screenshot -> zip
    private lateinit var tvShotStatus: TextView
    private lateinit var tvZipFolder: TextView
    private lateinit var btnZip: Button
    private lateinit var cbOverlay: CheckBox
    private var awaitingOverlayPermission = false
    private val overlayListener = android.widget.CompoundButton.OnCheckedChangeListener { _, checked ->
        onOverlayToggled(checked)
    }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) toast("Izin notifikasi ditolak — notifikasi tidak akan muncul")
        }

    private val imagePicker =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            if (uris.isNotEmpty()) readImages(uris)
        }

    private val importPicker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) runImport(uris)
        }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> onFolderPicked(uri) }

    private val pickModel =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) runModelTask { progress -> ModelManager.importFromUri(applicationContext, uri, progress) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        db = KnowledgeDb.get(this)

        // Edge-to-edge (targetSdk 35): beri ruang untuk status bar, navbar & keyboard
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }

        setupTabs()
        setupChat()
        setupKnowledge()
        setupModel()
        setupShot()
    }

    override fun onResume() {
        super.onResume()
        refreshModelStatus()
        refreshShot()
        if (::cbOverlay.isInitialized) {
            if (awaitingOverlayPermission) {
                awaitingOverlayPermission = false
                if (canOverlay()) refreshServiceForOverlay()      // izin baru diberikan: tombol melayang muncul
                else Settings(this).shotOverlay = false            // kembali tanpa memberi izin
            }
            syncOverlayCheckbox()
        }
        refreshKnowledge()
        if (!busy) loadHistory()   // sinkron dengan percakapan lewat notifikasi
    }

    // ================= Tabs =================

    private fun setupTabs() {
        pages = listOf(
            findViewById(R.id.pageChat), findViewById(R.id.pageKnowledge), findViewById(R.id.pageModel),
            findViewById(R.id.pageShot)
        )
        val tabs = findViewById<TabLayout>(R.id.tabs)
        listOf("Chat", "Knowledge", "Model", "Screenshot").forEach { tabs.addTab(tabs.newTab().setText(it)) }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = showPage(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
        // Belum ada model -> langsung ke tab Model
        val start = if (LlmEngine.modelFile(this) == null) 2 else 0
        showPage(start)
        tabs.getTabAt(start)?.select()
    }

    private fun showPage(pos: Int) {
        pages.forEachIndexed { i, p -> p.visibility = if (i == pos) View.VISIBLE else View.GONE }
    }

    // ================= Chat =================

    private fun setupChat() {
        rvChat = findViewById(R.id.rvChat)
        etInput = findViewById(R.id.etInput)
        btnSend = findViewById(R.id.btnSend)
        adapter = ChatAdapter()
        rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvChat.adapter = adapter
        btnSend.setOnClickListener { send() }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            ContextCompat.startForegroundService(this, Intent(this, AIForegroundService::class.java))
            toast("Service aktif — lihat notifikasi")
        }
        findViewById<Button>(R.id.btnCapture).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            ContextCompat.startForegroundService(this, Intent(this, AIForegroundService::class.java))
            // Dialog izin dari sistem: pilih "Mulai sekarang" / "Seluruh layar"
            startActivity(Intent(this, ScreenCaptureActivity::class.java))
        }
        findViewById<Button>(R.id.btnBackground).setOnClickListener { openBackgroundSettings() }
        findViewById<Button>(R.id.btnImage).setOnClickListener { imagePicker.launch("image/*") }

        val spMapel = findViewById<Spinner>(R.id.spMapel)
        spMapel.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Mapel: Umum", "Mapel: Biologi"))
        spMapel.setSelection(if (Settings(this).subject == "biologi") 1 else 0)
        spMapel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val subject = if (position == 1) "biologi" else "umum"
                Settings(this@MainActivity).subject = subject
                if (subject == "biologi") installBiologyPack(false)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            startService(Intent(this, AIForegroundService::class.java).setAction(AIForegroundService.ACTION_STOP))
            toast("Service dinonaktifkan")
        }
    }

    private fun loadHistory() {
        adapter.setAll(db.recentMemory(40).map { ChatMsg(it.role == "user", it.text) })
        if (adapter.itemCount > 0) rvChat.scrollToPosition(adapter.itemCount - 1)
    }

    private fun send() {
        val q = etInput.text.toString().trim()
        if (q.isEmpty() || busy) return
        etInput.text.clear()
        busy = true
        btnSend.isEnabled = false

        adapter.add(ChatMsg(true, q))
        val idx = adapter.add(ChatMsg(false, "⏳ Berpikir…"))
        rvChat.scrollToPosition(idx)

        lifecycleScope.launch {
            val reply = try {
                Responder.answer(applicationContext, q, onPartial = { partial ->
                    runOnUiThread {
                        adapter.items[idx].text = partial
                        adapter.notifyItemChanged(idx)
                        rvChat.scrollToPosition(idx)
                    }
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Error: ${e.message}"
            }
            adapter.items[idx].text = reply
            adapter.notifyItemChanged(idx)
            rvChat.scrollToPosition(idx)
            busy = false
            btnSend.isEnabled = true
            refreshKnowledge()
        }
    }

    // ================= Knowledge =================

    private fun setupKnowledge() {
        tvKnowCount = findViewById(R.id.tvKnowCount)
        lvKnowledge = findViewById(R.id.lvKnowledge)
        val etTitle = findViewById<EditText>(R.id.etTitle)
        val etContent = findViewById<EditText>(R.id.etContent)

        findViewById<Button>(R.id.btnLearn).setOnClickListener {
            val t = etTitle.text.toString().trim()
            val c = etContent.text.toString().trim()
            if (t.isEmpty() || c.isEmpty()) { toast("Topik dan isi wajib diisi"); return@setOnClickListener }
            db.addKnowledge(t, c)
            etTitle.text.clear(); etContent.text.clear()
            refreshKnowledge(); toast("Tersimpan")
        }

        findViewById<Button>(R.id.btnImport).setOnClickListener { importPicker.launch(arrayOf("*/*")) }
        findViewById<Button>(R.id.btnBioPack).setOnClickListener { installBiologyPack(true) }

        lvKnowledge.setOnItemClickListener { _, _, pos, _ ->
            val k = knowledge[pos]
            AlertDialog.Builder(this)
                .setTitle(k.title)
                .setMessage(k.content)
                .setPositiveButton("Tutup", null)
                .setNegativeButton("Hapus") { _, _ -> db.deleteKnowledge(k.id); refreshKnowledge() }
                .show()
        }

        findViewById<Button>(R.id.btnClearMemory).setOnClickListener {
            db.clearMemory(); adapter.setAll(emptyList()); toast("Memori chat dihapus")
        }
        findViewById<Button>(R.id.btnClearKnowledge).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Hapus semua knowledge?")
                .setMessage("Semua pengetahuan yang kamu ajarkan akan hilang.")
                .setPositiveButton("Hapus") { _, _ -> db.clearKnowledge(); refreshKnowledge() }
                .setNegativeButton("Batal", null)
                .show()
        }
    }

    private fun refreshKnowledge() {
        knowledge = db.listKnowledge()
        val total = db.countKnowledge()
        tvKnowCount.text = "Pengetahuan tersimpan: $total" +
            (if (total > knowledge.size) " (menampilkan ${knowledge.size} terbaru)" else "") +
            " — ketuk untuk lihat / hapus"
        lvKnowledge.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, knowledge.map { it.title })
    }

    /** Paket materi Biologi SMA bawaan (±130 entri). Otomatis terpasang sekali saat memilih Mapel: Biologi. */
    private fun installBiologyPack(force: Boolean) {
        val settings = Settings(this)
        if (!force && settings.biologyPackInstalled) return
        lifecycleScope.launch {
            try {
                val r = KnowledgeImporter.importAsset(applicationContext, "paket_biologi.txt")
                settings.biologyPackInstalled = true
                refreshKnowledge()
                toast("📗 Paket Biologi: ${r.added} materi ditambahkan, ${r.skipped} sudah ada")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Gagal memasang paket Biologi: ${e.message}")
            }
        }
    }

    private fun readImages(uris: List<Uri>) {
        toast("Membaca ${uris.size} gambar…")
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
            toast(if (ok > 0) "✅ $ok gambar dibaca. Tekan JAWAB di notifikasi." else "Tidak ada teks / objek terbaca")
            ContextCompat.startForegroundService(this@MainActivity, Intent(this@MainActivity, AIForegroundService::class.java))
        }
    }

    private fun runImport(uris: List<Uri>) {
        val btn = findViewById<Button>(R.id.btnImport)
        btn.isEnabled = false
        lifecycleScope.launch {
            try {
                val r = KnowledgeImporter.import(applicationContext, uris) { msg ->
                    runOnUiThread { tvKnowCount.text = msg }
                }
                refreshKnowledge()
                toast("✅ ${r.added} ditambahkan, ${r.skipped} dilewati (duplikat / kosong)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refreshKnowledge()
                toast("Gagal impor: ${e.message}")
            } finally {
                btn.isEnabled = true
            }
        }
    }

    // ================= Screenshot -> ZIP =================

    private fun setupShot() {
        tvShotStatus = findViewById(R.id.tvShotStatus)
        tvZipFolder = findViewById(R.id.tvZipFolder)
        btnZip = findViewById(R.id.btnZip)
        val settings = Settings(this)

        findViewById<Button>(R.id.btnShotEnable).setOnClickListener {
            if (ScreenGrabber.active) {
                toast("Izin screenshot sudah aktif")
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            ContextCompat.startForegroundService(this, Intent(this, AIForegroundService::class.java))
            startActivity(
                Intent(this, ScreenCaptureActivity::class.java)
                    .putExtra(ScreenCaptureActivity.EXTRA_MODE, ScreenCaptureActivity.MODE_SHOT)
            )
        }

        findViewById<Button>(R.id.btnShotNow).setOnClickListener {
            if (!ScreenGrabber.active) {
                toast("Aktifkan izin screenshot dulu")
                return@setOnClickListener
            }
            ContextCompat.startForegroundService(
                this,
                Intent(this, AIForegroundService::class.java)
                    .setAction(AIForegroundService.ACTION_SHOT)
                    .putExtra(AIForegroundService.EXTRA_DELAY_MS, 3000L)
            )
            toast("Pindah ke layar yang mau diambil… (3 detik)")
            moveTaskToBack(true)
        }

        btnZip.setOnClickListener { zipNow() }

        findViewById<Button>(R.id.btnShotClear).setOnClickListener {
            val n = ShotStore.count(this)
            if (n == 0) { toast("Tidak ada screenshot sementara"); return@setOnClickListener }
            AlertDialog.Builder(this)
                .setTitle("Kosongkan $n screenshot?")
                .setMessage("Screenshot sementara akan dihapus tanpa dibuat ZIP.")
                .setPositiveButton("Hapus") { _, _ -> ShotStore.clear(this); refreshShot(); notifyServiceRefresh() }
                .setNegativeButton("Batal", null)
                .show()
        }

        // Format gambar
        val spFormat = findViewById<Spinner>(R.id.spShotFormat)
        spFormat.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Format: PNG (tajam, file lebih besar)", "Format: JPG (file lebih kecil)")
        )
        spFormat.setSelection(if (settings.shotFormat == "jpg") 1 else 0)
        spFormat.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                settings.shotFormat = if (position == 1) "jpg" else "png"
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Jeda sebelum layar diambil
        val delays = listOf(500, 800, 1000, 1500, 2000)
        val spDelay = findViewById<Spinner>(R.id.spShotDelay)
        spDelay.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Jeda: 0,5 detik", "Jeda: 0,8 detik (disarankan)", "Jeda: 1 detik", "Jeda: 1,5 detik", "Jeda: 2 detik")
        )
        spDelay.setSelection(delays.indexOf(settings.shotDelayMs).let { if (it >= 0) it else 1 })
        spDelay.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                settings.shotDelayMs = delays[position]
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val cbClear = findViewById<CheckBox>(R.id.cbClearAfter)
        cbClear.isChecked = settings.zipClearAfter
        cbClear.setOnCheckedChangeListener { _, checked -> settings.zipClearAfter = checked }

        cbOverlay = findViewById(R.id.cbOverlay)
        syncOverlayCheckbox()

        val cbNotif = findViewById<CheckBox>(R.id.cbShotNotif)
        cbNotif.isChecked = settings.shotNotif
        cbNotif.setOnCheckedChangeListener { _, checked ->
            settings.shotNotif = checked
            notifyServiceRefresh()
        }

        findViewById<Button>(R.id.btnPickFolder).setOnClickListener { pickFolder.launch(null) }
        findViewById<Button>(R.id.btnResetFolder).setOnClickListener {
            releaseFolderPermission(settings.zipTreeUri)
            settings.zipTreeUri = null
            refreshShot()
            toast("Folder dikembalikan ke bawaan")
        }
    }

    private fun canOverlay() = android.provider.Settings.canDrawOverlays(this)

    /** Samakan centang dengan kenyataan (pengaturan + izin) tanpa memicu listener. */
    private fun syncOverlayCheckbox() {
        val on = Settings(this).shotOverlay && canOverlay()
        cbOverlay.setOnCheckedChangeListener(null)
        cbOverlay.isChecked = on
        cbOverlay.setOnCheckedChangeListener(overlayListener)
    }

    private fun onOverlayToggled(checked: Boolean) {
        val settings = Settings(this)
        if (checked && !canOverlay()) {
            // Kirim user ke layar izin; sepulang dari sana onResume menyelesaikannya
            settings.shotOverlay = true
            awaitingOverlayPermission = true
            toast("Aktifkan izin \"Tampilkan di atas aplikasi lain\" untuk Wislafa AI, lalu kembali")
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        settings.shotOverlay = checked
        refreshServiceForOverlay()
    }

    /** Jalankan / segarkan service supaya tombol melayang langsung muncul atau hilang. */
    private fun refreshServiceForOverlay() {
        if (Settings(this).shotOverlay || AIForegroundService.running) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, AIForegroundService::class.java).setAction(AIForegroundService.ACTION_SHOT_REFRESH)
            )
        }
    }

    private fun onFolderPicked(uri: Uri?) {
        if (uri == null) return
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (e: Exception) {
            toast("Folder ini tidak bisa dipakai: ${e.message}")
            return
        }
        val settings = Settings(this)
        val old = settings.zipTreeUri
        if (old != null && old != uri.toString()) releaseFolderPermission(old)
        settings.zipTreeUri = uri.toString()
        refreshShot()
        toast("Folder ZIP diatur")
    }

    private fun releaseFolderPermission(uriString: String?) {
        if (uriString == null) return
        runCatching {
            contentResolver.releasePersistableUriPermission(
                Uri.parse(uriString),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }

    private fun zipNow() {
        if (ShotStore.count(this) == 0) { toast("Belum ada screenshot"); return }
        btnZip.isEnabled = false
        lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.IO) { ShotStore.zipAll(applicationContext) }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("✅ ZIP jadi")
                    .setMessage("${r.where}\n\n${r.count} gambar • ${ShotStore.mb(r.bytes)}")
                    .setPositiveButton("OK", null)
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Gagal membuat ZIP: ${e.message}")
            } finally {
                btnZip.isEnabled = true
                refreshShot()
                notifyServiceRefresh()
            }
        }
    }

    /** Segarkan notifikasi service (jumlah screenshot) kalau service sedang berjalan. */
    private fun notifyServiceRefresh() {
        if (AIForegroundService.running) {
            startService(Intent(this, AIForegroundService::class.java).setAction(AIForegroundService.ACTION_SHOT_REFRESH))
        }
    }

    private fun refreshShot() {
        val n = ShotStore.count(this)
        val perm = if (ScreenGrabber.active) "Izin screenshot: aktif ✅" else "Izin screenshot: belum aktif — ketuk Aktifkan"
        tvShotStatus.text = "📷 Screenshot sementara: $n (${ShotStore.mb(ShotStore.totalBytes(this))})\n$perm"
        tvZipFolder.text = "ZIP disimpan ke:\n${ShotStore.destinationLabel(this)}"
        btnZip.text = "Jadikan 1 ZIP ($n)"
    }

    // ================= Izin latar belakang =================

    private fun openBackgroundSettings() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:$packageName"))
                )
                toast("Pilih \"Izinkan\", lalu tekan tombol ini sekali lagi untuk pengaturan mulai otomatis")
                return
            } catch (_: Exception) {
            }
        }
        toast("Aktifkan \"Mulai otomatis\" / \"Aktivitas latar belakang\" untuk Wislafa AI, dan kunci app di menu recent")
        val oem = listOf(
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        )
        for (cn in oem) {
            try {
                startActivity(Intent().setComponent(cn))
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
        }
    }

    // ================= Model =================

    private fun setupModel() {
        tvModelStatus = findViewById(R.id.tvModelStatus)
        etUrl = findViewById(R.id.etUrl)
        btnDownload = findViewById(R.id.btnDownload)
        btnPickFile = findViewById(R.id.btnPickFile)
        pbModel = findViewById(R.id.pbModel)
        tvProgress = findViewById(R.id.tvProgress)

        etUrl.setText(ModelManager.DEFAULT_URL)
        findViewById<Button>(R.id.btnQwen05).setOnClickListener { etUrl.setText(ModelManager.DEFAULT_URL) }
        findViewById<Button>(R.id.btnQwen15).setOnClickListener { etUrl.setText(ModelManager.QWEN_1_5B_URL) }

        btnDownload.setOnClickListener {
            if (modelJob?.isActive == true) { modelJob?.cancel(); return@setOnClickListener }   // tombol = Batal
            val url = etUrl.text.toString().trim()
            if (!url.startsWith("https://")) { toast("URL harus diawali https://"); return@setOnClickListener }
            runModelTask { progress -> ModelManager.download(applicationContext, url, progress) }
        }
        btnPickFile.setOnClickListener { pickModel.launch(arrayOf("*/*")) }
    }

    private fun runModelTask(block: suspend ((Long, Long) -> Unit) -> String) {
        if (modelJob?.isActive == true) return
        btnDownload.text = "Batal"
        btnPickFile.isEnabled = false
        pbModel.visibility = View.VISIBLE
        pbModel.isIndeterminate = true

        modelJob = lifecycleScope.launch {
            try {
                val name = block { done, total -> runOnUiThread { showProgress(done, total) } }
                toast("Model terpasang: $name")
            } catch (e: CancellationException) {
                toast("Dibatalkan")
            } catch (e: Exception) {
                toast("Gagal: ${e.message}")
            } finally {
                btnDownload.text = "Unduh Model"
                btnPickFile.isEnabled = true
                pbModel.visibility = View.GONE
                tvProgress.text = ""
                refreshModelStatus()
            }
        }
    }

    private fun showProgress(done: Long, total: Long) {
        if (total > 0) {
            pbModel.isIndeterminate = false
            pbModel.max = 100
            pbModel.progress = (done * 100 / total).toInt()
            tvProgress.text = "${done shr 20} / ${total shr 20} MB"
        } else {
            tvProgress.text = "${done shr 20} MB"
        }
    }

    private fun refreshModelStatus() {
        val f = LlmEngine.modelFile(this)
        tvModelStatus.text = if (f != null) "🧠 Terpasang: ${f.name} (${f.length() shr 20} MB)"
        else "⚠️ Model belum terpasang"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
