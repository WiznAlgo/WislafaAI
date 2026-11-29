package id.winatra.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Membaca gambar dari galeri / hasil "Bagikan": teks di dalam gambar (OCR) + label objek kasar
 * (ML Kit Image Labeling, on-device). Ini BUKAN pemahaman gambar penuh seperti model visi.
 */
object PhotoReader {
    private const val MAX_SIDE = 2400
    private val labeler by lazy { ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS) }
    private val GENERIC = setOf(
        "Font", "Text", "Rectangle", "Screenshot", "Design", "Pattern", "Circle", "Line", "Number", "Paper",
        "Technology", "Material property", "Electric blue", "Parallel", "Slope", "Symmetry", "Art", "Gadget", "Document"
    )

    suspend fun read(context: Context, uri: Uri): String = withContext(Dispatchers.Default) {
        val bmp = decode(context, uri) ?: error("Gambar tidak bisa dibuka")
        try {
            val ocr = Ocr.read(bmp).trim()
            val labels = describe(bmp)
            buildString {
                append(ocr)
                if (labels.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("[Gambar: ").append(labels.joinToString(", ")).append("]")
                }
            }
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun describe(bmp: Bitmap): List<String> = suspendCancellableCoroutine { cont ->
        labeler.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { ls ->
                cont.resume(
                    ls.filter { it.confidence >= 0.6f && it.text !in GENERIC }
                        .take(6)
                        .map { "${it.text} ${(it.confidence * 100).toInt()}%" }
                )
            }
            .addOnFailureListener { cont.resume(emptyList()) }
    }

    private fun decode(context: Context, uri: Uri): Bitmap? = try {
        if (Build.VERSION.SDK_INT >= 28) {
            val src = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val side = max(info.size.width, info.size.height)
                if (side > MAX_SIDE) decoder.setTargetSampleSize(ceil(side.toDouble() / MAX_SIDE).toInt())
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val side = max(bounds.outWidth, bounds.outHeight)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = if (side > MAX_SIDE) ceil(side.toDouble() / MAX_SIDE).toInt() else 1
            }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }
    } catch (e: Exception) {
        null
    }
}
