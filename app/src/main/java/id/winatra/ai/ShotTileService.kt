package id.winatra.ai

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Tombol "Screenshot ZIP" di panel cepat (terpisah dari "Tangkap Soal" yang memakai OCR).
 * Ketuk -> panel menutup sendiri -> layar diambil apa adanya (PNG/JPG) dan disimpan sementara.
 * Menggabungkan jadi ZIP dilakukan dari notifikasi (tombol ZIP) atau tab Screenshot di app.
 * Kalau izin tangkap layar belum aktif, ketukan pertama meminta izinnya.
 */
class ShotTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, ScreenCaptureActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ScreenCaptureActivity.EXTRA_MODE, ScreenCaptureActivity.MODE_SHOT)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this, 22, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val active = ScreenGrabber.active
        val n = ShotStore.count(this)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Screenshot ZIP"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (active) "Tersimpan: $n" else "Ketuk untuk aktifkan"
        }
        tile.updateTile()
    }
}
