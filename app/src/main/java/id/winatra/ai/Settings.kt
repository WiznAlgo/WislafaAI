package id.winatra.ai

import android.content.Context

class Settings(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("winatra", Context.MODE_PRIVATE)

    /** Nama file model di filesDir/models/ */
    var modelName: String?
        get() = p.getString("model", null)
        set(v) = p.edit().putString("model", v).apply()

    /** Mata pelajaran aktif: "umum" atau "biologi". */
    var subject: String
        get() = p.getString("subject", "umum") ?: "umum"
        set(v) = p.edit().putString("subject", v).apply()

    var biologyPackInstalled: Boolean
        get() = p.getBoolean("bio_pack", false)
        set(v) = p.edit().putBoolean("bio_pack", v).apply()

    // ---------------- Screenshot -> ZIP ----------------

    /** Format gambar screenshot: "png" (tajam) atau "jpg" (lebih kecil). */
    var shotFormat: String
        get() = p.getString("shot_format", "png") ?: "png"
        set(v) = p.edit().putString("shot_format", v).apply()

    /** Jeda (ms) antara tombol ditekan dan layar diambil, supaya panel notifikasi sempat menutup. */
    var shotDelayMs: Int
        get() = p.getInt("shot_delay", 800)
        set(v) = p.edit().putInt("shot_delay", v).apply()

    /** Folder tujuan ZIP (URI pohon SAF). null = Download/WislafaAI. */
    var zipTreeUri: String?
        get() = p.getString("zip_tree", null)
        set(v) = p.edit().putString("zip_tree", v).apply()

    /** Hapus screenshot sementara setelah ZIP berhasil dibuat. */
    var zipClearAfter: Boolean
        get() = p.getBoolean("zip_clear_after", true)
        set(v) = p.edit().putBoolean("zip_clear_after", v).apply()

    /** Tampilkan notifikasi tombol SS / ZIP / HAPUS. */
    var shotNotif: Boolean
        get() = p.getBoolean("shot_notif", true)
        set(v) = p.edit().putBoolean("shot_notif", v).apply()

    /** Tombol melayang SS / ZIP di atas aplikasi lain (butuh izin "Tampilkan di atas aplikasi lain"). */
    var shotOverlay: Boolean
        get() = p.getBoolean("shot_overlay", false)
        set(v) = p.edit().putBoolean("shot_overlay", v).apply()

    var overlayX: Int
        get() = p.getInt("overlay_x", 24)
        set(v) = p.edit().putInt("overlay_x", v).apply()

    var overlayY: Int
        get() = p.getInt("overlay_y", 400)
        set(v) = p.edit().putInt("overlay_y", v).apply()
}
