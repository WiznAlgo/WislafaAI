package id.winatra.ai

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Screenshot MURNI (PNG / JPG), tanpa OCR dan tanpa AI.
 *
 * - Setiap screenshot disimpan sebagai file di penyimpanan privat app (filesDir/shots) sampai
 *   kamu menekan "Jadikan 1 ZIP". Tidak muncul di galeri.
 * - ZIP ditulis ke folder pilihan di Settings (default: Download/WislafaAI).
 */
object ShotStore {
    const val MAX = 500
    private const val JPG_QUALITY = 92
    private const val DEFAULT_REL_DIR = "Download/WislafaAI"

    private val zipLock = Any()

    class ZipResult(val where: String, val count: Int, val bytes: Long)

    private fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "shots").apply { mkdirs() }

    /** Urut dari yang paling lama ke terbaru (nama file memuat waktu). */
    fun files(context: Context): List<File> =
        dir(context).listFiles { f -> f.isFile && (f.name.endsWith(".png") || f.name.endsWith(".jpg")) }
            ?.sortedBy { it.name }
            ?: emptyList()

    fun count(context: Context): Int = files(context).size

    fun totalBytes(context: Context): Long = files(context).sumOf { it.length() }

    fun mb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1048576.0)

    /** Simpan [bmp] (pemanggil tetap wajib recycle). Mengembalikan jumlah screenshot setelah ditambah. */
    fun add(context: Context, bmp: Bitmap): Int {
        val d = dir(context)
        val png = Settings(context).shotFormat != "jpg"
        val ext = if (png) "png" else "jpg"
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val name = "shot_$stamp.$ext"
        val tmp = File(d, "$name.part")
        try {
            tmp.outputStream().buffered().use { out ->
                val ok = if (png) bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                else bmp.compress(Bitmap.CompressFormat.JPEG, JPG_QUALITY, out)
                if (!ok) throw IllegalStateException("Gagal menyandikan gambar")
            }
            if (!tmp.renameTo(File(d, name))) throw IllegalStateException("Gagal menyimpan file")
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        return count(context)
    }

    /** Hapus screenshot terakhir. Mengembalikan jumlah yang tersisa, atau -1 kalau sudah kosong. */
    fun removeLast(context: Context): Int {
        val last = files(context).lastOrNull() ?: return -1
        last.delete()
        return count(context)
    }

    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }

    // ================================================================ ZIP

    /**
     * Gabungkan semua screenshot sementara jadi satu ZIP. Blocking: panggil dari thread IO.
     * Kalau pengaturan "kosongkan setelah ZIP" aktif, hanya file yang masuk ZIP yang dihapus
     * (screenshot yang diambil saat ZIP berjalan tetap aman), dan hanya kalau ZIP sukses.
     */
    fun zipAll(context: Context): ZipResult = synchronized(zipLock) {
        val src = files(context)
        if (src.isEmpty()) throw IllegalStateException("Belum ada screenshot")

        val settings = Settings(context)
        val name = "Screenshot_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".zip"
        val dest = openDestination(context, name, settings.zipTreeUri)

        try {
            ZipOutputStream(BufferedOutputStream(dest.out, 64 * 1024)).use { zos ->
                zos.setLevel(Deflater.NO_COMPRESSION)      // PNG/JPG sudah terkompresi
                src.forEachIndexed { i, f ->
                    val entry = ZipEntry(String.format(Locale.US, "%03d_%s", i + 1, f.name))
                    entry.time = f.lastModified()
                    zos.putNextEntry(entry)
                    f.inputStream().use { it.copyTo(zos, 64 * 1024) }
                    zos.closeEntry()
                }
            }
            dest.commit()
        } catch (e: Exception) {
            dest.abort()
            throw e
        }

        val bytes = src.sumOf { it.length() }
        if (settings.zipClearAfter) src.forEach { it.delete() }
        ZipResult(dest.where, src.size, bytes)
    }

    // ================================================================ tujuan simpan

    private class Dest(
        val out: OutputStream,
        val where: String,
        val commit: () -> Unit,
        val abort: () -> Unit
    )

    private fun openDestination(context: Context, name: String, treeUri: String?): Dest {
        val resolver = context.contentResolver

        // 1) Folder pilihan user (Storage Access Framework)
        if (treeUri != null) {
            try {
                val tree = Uri.parse(treeUri)
                val parent = DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree)
                )
                val doc = DocumentsContract.createDocument(resolver, parent, "application/zip", name)
                    ?: throw IllegalStateException("provider menolak membuat file")
                val out = resolver.openOutputStream(doc)
                    ?: throw IllegalStateException("tidak bisa menulis ke file")
                return Dest(
                    out, folderLabel(tree) + "/" + name,
                    commit = {},
                    abort = { runCatching { DocumentsContract.deleteDocument(resolver, doc) } }
                )
            } catch (e: Exception) {
                throw IllegalStateException(
                    "Folder tujuan tidak bisa diakses (${e.message}). Pilih ulang folder di tab Screenshot."
                )
            }
        }

        // 2) Default Android 10+: Download/WislafaAI lewat MediaStore (tanpa izin tambahan)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT_REL_DIR)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Gagal membuat file di $DEFAULT_REL_DIR")
            val out = resolver.openOutputStream(uri)
            if (out == null) {
                runCatching { resolver.delete(uri, null, null) }
                throw IllegalStateException("Gagal menulis ke $DEFAULT_REL_DIR")
            }
            return Dest(
                out, "$DEFAULT_REL_DIR/$name",
                commit = {
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                },
                abort = { runCatching { resolver.delete(uri, null, null) } }
            )
        }

        // 3) Android 8-9: folder app (tidak perlu izin penyimpanan)
        val f = File(fallbackDir(context), name)
        return Dest(f.outputStream(), f.absolutePath, commit = {}, abort = { f.delete() })
    }

    private fun fallbackDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "zip").apply { mkdirs() }

    private fun folderLabel(tree: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return tree.toString()
        return if (id.startsWith("primary:")) "Memori internal/" + id.removePrefix("primary:").trimEnd('/')
        else id.replace(":", "/").trimEnd('/')
    }

    /** Teks "ZIP disimpan ke..." untuk ditampilkan di pengaturan. */
    fun destinationLabel(context: Context): String {
        val t = Settings(context).zipTreeUri
        if (t != null) return folderLabel(Uri.parse(t))
        return if (Build.VERSION.SDK_INT >= 29) "$DEFAULT_REL_DIR  (bawaan)"
        else fallbackDir(context).absolutePath + "  (bawaan)"
    }
}
