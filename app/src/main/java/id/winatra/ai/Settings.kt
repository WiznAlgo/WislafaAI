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
}
