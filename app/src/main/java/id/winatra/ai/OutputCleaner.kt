package id.winatra.ai

/**
 * Membersihkan teks mentah dari model sebelum ditampilkan / disimpan.
 *
 *  - Blok penalaran Qwen3 / DeepSeek: <think> ... </think> dibuang.
 *  - Kasus template yang sudah membuka <think> sendiri (yang muncul hanya "...</think>jawaban").
 *  - Saat streaming, blok <think> yang belum ditutup juga disembunyikan (jawaban belum ada).
 *  - Token spesial template (ChatML, Gemma, Llama 3) yang bocor ke keluaran dibuang.
 */
object OutputCleaner {
    private val OPT = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    private val THINK_BLOCK = Regex("<think>.*?</think>", OPT)
    private val THINK_OPEN = Regex("<think>.*$", OPT)       // belum ditutup (masih berpikir)
    private val SPECIAL = Regex(
        "<end_of_turn>|<start_of_turn>(?:user|model)?|<\\|eot_id\\|>|<\\|im_end\\|>|" +
            "<\\|im_start\\|>(?:system|user|assistant)?|<\\|endoftext\\|>|<eos>|<bos>",
        RegexOption.IGNORE_CASE
    )
    // Potongan tag yang baru setengah tertulis di ujung teks, mis. "<thi" atau "<|im_e"
    private val PARTIAL_TAG = Regex("<[/|a-z_]{0,12}$", RegexOption.IGNORE_CASE)

    /** Untuk hasil akhir. */
    fun clean(raw: String): String {
        var t = raw
        if (!t.contains("<think>", ignoreCase = true) && t.contains("</think>", ignoreCase = true)) {
            t = t.substring(t.lastIndexOf("</think>", ignoreCase = true) + "</think>".length)
        }
        t = THINK_BLOCK.replace(t, "")
        t = THINK_OPEN.replace(t, "")
        t = SPECIAL.replace(t, "")
        return t.trim()
    }

    /** Untuk tampilan streaming: sama seperti [clean], plus menyembunyikan potongan tag di ujung. */
    fun cleanStreaming(raw: String): String = PARTIAL_TAG.replace(clean(raw), "").trimEnd()

    /** True kalau model masih di dalam blok <think> (belum ada jawaban). */
    fun isThinking(raw: String): Boolean {
        val open = raw.lastIndexOf("<think>", ignoreCase = true)
        return open >= 0 && raw.indexOf("</think>", open, ignoreCase = true) < 0
    }
}
