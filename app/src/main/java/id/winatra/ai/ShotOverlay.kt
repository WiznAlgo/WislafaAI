package id.winatra.ai

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Tombol melayang "≡ | 📷 | ZIP n | ↶ | ✕" di atas semua aplikasi.
 *
 * Dipakai sebagai pengganti tombol notifikasi / tile yang di sebagian HP tidak bisa diketuk.
 * Semua ketukan ditangani langsung di dalam app (tanpa PendingIntent), jadi tidak bergantung
 * pada ROM. Bagian "≡" dipakai untuk menggeser posisi tombol; posisinya diingat.
 *
 * Butuh izin "Tampilkan di atas aplikasi lain" (SYSTEM_ALERT_WINDOW).
 * Selama screenshot diambil, tombol disembunyikan ([hideForCapture]) supaya tidak ikut masuk gambar.
 */
class ShotOverlay(
    private val context: Context,
    private val onShot: () -> Unit,
    private val onZip: () -> Unit,
    private val onUndo: () -> Unit,
    private val onClose: () -> Unit
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val settings = Settings(context)

    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var zipBtn: TextView? = null

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    val isShowing: Boolean get() = root != null

    @SuppressLint("ClickableViewAccessibility")
    fun show(count: Int, busy: Boolean) {
        if (root != null) {
            refresh(count, busy)
            return
        }

        fun label(text: String, size: Float = 15f) = TextView(context).apply {
            this.text = text
            textSize = size
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(9), dp(11), dp(9))
        }

        val handle = label("≡", 18f)
        val shot = label("📷").apply { setOnClickListener { onShot() } }
        val zip = label("ZIP $count").apply { setOnClickListener { onZip() } }
        val undo = label("↶").apply { setOnClickListener { onUndo() } }
        val close = label("✕").apply { setOnClickListener { onClose() } }

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(215, 28, 28, 32))
                cornerRadius = dp(26).toFloat()
            }
            elevation = dp(6).toFloat()
            addView(handle)
            addView(shot)
            addView(zip)
            addView(undo)
            addView(close)
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = settings.overlayX
            y = settings.overlayY
        }

        // Geser lewat "≡"
        handle.setOnTouchListener(object : View.OnTouchListener {
            var startX = 0
            var startY = 0
            var downX = 0f
            var downY = 0f

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                val p = params ?: return false
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = p.x; startY = p.y
                        downX = e.rawX; downY = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        p.x = (startX + (e.rawX - downX)).toInt().coerceAtLeast(0)
                        p.y = (startY + (e.rawY - downY)).toInt().coerceAtLeast(0)
                        root?.let { runCatching { wm.updateViewLayout(it, p) } }
                    }
                    MotionEvent.ACTION_UP -> {
                        settings.overlayX = p.x
                        settings.overlayY = p.y
                    }
                }
                return true
            }
        })

        wm.addView(bar, lp)   // bisa melempar exception kalau izin dicabut: ditangkap pemanggil
        root = bar
        params = lp
        zipBtn = zip
        refresh(count, busy)
    }

    fun refresh(count: Int, busy: Boolean) {
        zipBtn?.text = if (busy) "ZIP…" else "ZIP $count"
    }

    /** Sembunyikan sementara (tetap ada di window, tapi tidak digambar) supaya tidak masuk screenshot. */
    fun hideForCapture() {
        root?.visibility = View.INVISIBLE
    }

    fun restore() {
        root?.visibility = View.VISIBLE
    }

    fun remove() {
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        params = null
        zipBtn = null
    }
}
