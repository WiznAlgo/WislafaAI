package id.winatra.ai

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ImportResult(val added: Int, val skipped: Int)

/**
 * Impor pengetahuan dalam jumlah banyak dari file:
 *  - .csv / .tsv  : kolom judul + isi (header boleh: judul/title/topik/pertanyaan ... isi/content/jawaban ...)
 *  - .json        : [{"judul":"..","isi":".."}, ...]  atau  {"judul": "isi", ...}
 *  - .db/.sqlite  : tabel apa pun yang punya kolom judul + isi (mis. ekspor dari app ini)
 *  - .txt / .md   : "Judul | isi" per baris, atau paragraf (judul dari heading / baris pertama)
 * Semua dimasukkan dalam satu transaksi; entri yang sama persis dilewati.
 */
object KnowledgeImporter {
    private const val CHUNK = 600

    private val TITLE_KEYS = listOf("judul", "title", "topik", "topic", "pertanyaan", "question", "nama", "name", "key", "q")
    private val CONTENT_KEYS = listOf("isi", "content", "jawaban", "answer", "deskripsi", "description", "keterangan", "text", "value", "a")

    suspend fun import(
        context: Context,
        uris: List<Uri>,
        onProgress: (String) -> Unit
    ): ImportResult = withContext(Dispatchers.IO) {
        val w = KnowledgeDb.get(context).beginBulk()
        try {
            for (uri in uris) {
                val name = displayName(context, uri)
                val lower = name.lowercase()
                onProgress("Membaca $name … (${w.added} masuk)")
                when {
                    lower.endsWith(".db") || lower.endsWith(".sqlite") || lower.endsWith(".sqlite3") ->
                        importSqlite(context, uri, w)
                    lower.endsWith(".json") -> importJson(readText(context, uri), w, name)
                    lower.endsWith(".csv") || lower.endsWith(".tsv") -> {
                        val text = readText(context, uri)
                        val delim = if (lower.endsWith(".tsv")) '\t' else detectDelimiter(text)
                        importCsv(text, delim, w)
                    }
                    else -> importText(readText(context, uri), w, name.substringBeforeLast('.'))
                }
            }
            w.finish()
        } catch (e: Exception) {
            w.abort()
            throw e
        }
        ImportResult(w.added, w.skipped)
    }

    /** Memasang paket bawaan dari folder assets (mis. paket_biologi.txt). */
    suspend fun importAsset(context: Context, assetName: String): ImportResult = withContext(Dispatchers.IO) {
        val text = context.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val w = KnowledgeDb.get(context).beginBulk()
        try {
            importText(text, w, assetName.substringBeforeLast('.'))
            w.finish()
        } catch (e: Exception) {
            w.abort()
            throw e
        }
        ImportResult(w.added, w.skipped)
    }

    // ------------------------------------------------------------------ util

    private fun displayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: "file"
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment ?: "file"
    }

    private fun readText(context: Context, uri: Uri): String {
        val raw = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: error("Tidak bisa membuka file")
        return raw.removePrefix("\uFEFF")
    }

    private fun shortTitle(s: String, max: Int = 60): String {
        val one = s.trim().replace(Regex("\\s+"), " ")
        return if (one.length <= max) one else one.take(max).trimEnd() + "…"
    }

    /** Pecah isi panjang jadi potongan ± CHUNK karakter (per kalimat) supaya muat di konteks model kecil. */
    private fun chunk(content: String): List<String> {
        val text = content.trim()
        if (text.length <= CHUNK + 100) return listOf(text)
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (sentence in text.split(Regex("(?<=[.!?])\\s+"))) {
            if (sb.isNotEmpty() && sb.length + sentence.length + 1 > CHUNK) {
                out += sb.toString().trim()
                sb.setLength(0)
            }
            sb.append(sentence).append(' ')
        }
        if (sb.isNotBlank()) out += sb.toString().trim()
        return out
    }

    private fun addChunked(w: KnowledgeDb.BulkWriter, title: String, content: String) {
        val parts = chunk(content)
        if (parts.size == 1) {
            w.add(title, parts[0])
        } else {
            parts.forEachIndexed { i, p -> w.add("$title (${i + 1})", p) }
        }
    }

    // ------------------------------------------------------------------ CSV / TSV

    private fun detectDelimiter(text: String): Char {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() } ?: return ','
        val counts = listOf(',', ';', '\t').associateWith { d -> first.count { it == d } }
        return counts.maxByOrNull { it.value }?.takeIf { it.value > 0 }?.key ?: ','
    }

    private fun parseCsv(text: String, delim: Char): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { sb.append('"'); i++ } else inQuotes = false
                } else sb.append(ch)
            } else {
                when {
                    ch == '"' -> inQuotes = true
                    ch == delim -> { row.add(sb.toString()); sb.setLength(0) }
                    ch == '\n' -> {
                        row.add(sb.toString()); sb.setLength(0)
                        rows.add(row); row = ArrayList()
                    }
                    ch == '\r' -> {}
                    else -> sb.append(ch)
                }
            }
            i++
        }
        if (sb.isNotEmpty() || row.isNotEmpty()) { row.add(sb.toString()); rows.add(row) }
        return rows
    }

    private fun importCsv(text: String, delim: Char, w: KnowledgeDb.BulkWriter) {
        val rows = parseCsv(text, delim).filter { r -> r.any { it.isNotBlank() } }
        if (rows.isEmpty()) return
        val header = rows[0].map { it.trim().lowercase() }
        var ti = header.indexOfFirst { it in TITLE_KEYS }
        var ci = header.indexOfFirst { it in CONTENT_KEYS }
        val hasHeader = ti >= 0 && ci >= 0 && ti != ci
        if (!hasHeader) { ti = 0; ci = 1 }
        for (r in rows.drop(if (hasHeader) 1 else 0)) {
            if (r.size == 1) {
                addChunked(w, shortTitle(r[0]), r[0])
            } else if (ti < r.size && ci < r.size) {
                addChunked(w, r[ti], r[ci])
            } else w.add("", "")      // baris rusak: dihitung dilewati
        }
    }

    // ------------------------------------------------------------------ JSON

    private fun pick(o: JSONObject, keys: List<String>): String? {
        for (k in keys) {
            val real = o.keys().asSequence().firstOrNull { it.equals(k, ignoreCase = true) } ?: continue
            val v = o.opt(real)
            if (v is String && v.isNotBlank()) return v
            if (v != null && v != JSONObject.NULL && v !is JSONArray && v !is JSONObject) return v.toString()
        }
        return null
    }

    private fun importJsonArray(arr: JSONArray, w: KnowledgeDb.BulkWriter, base: String) {
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is JSONObject -> {
                    var t = pick(item, TITLE_KEYS)
                    var c = pick(item, CONTENT_KEYS)
                    if (t == null || c == null) {
                        // fallback: dua nilai teks pertama
                        val strs = item.keys().asSequence().mapNotNull { item.opt(it) as? String }.filter { it.isNotBlank() }.toList()
                        if (strs.size >= 2) { t = strs[0]; c = strs[1] } else if (strs.size == 1) { c = strs[0]; t = shortTitle(strs[0]) }
                    }
                    if (t != null && c != null) addChunked(w, t, c) else w.add("", "")
                }
                is String -> addChunked(w, shortTitle(item), item)
                else -> w.add("", "")
            }
        }
    }

    private fun importJson(text: String, w: KnowledgeDb.BulkWriter, name: String) {
        val t = text.trim()
        if (t.startsWith("[")) {
            importJsonArray(JSONArray(t), w, name)
            return
        }
        val obj = JSONObject(t)
        for (k in listOf("data", "items", "entries", "knowledge", "pengetahuan", "list")) {
            val real = obj.keys().asSequence().firstOrNull { it.equals(k, true) } ?: continue
            val v = obj.opt(real)
            if (v is JSONArray) { importJsonArray(v, w, name); return }
        }
        // objek peta: {"judul": "isi", ...}
        for (key in obj.keys()) {
            val v = obj.opt(key)
            if (v is String) addChunked(w, key, v) else w.add("", "")
        }
    }

    // ------------------------------------------------------------------ TXT / MD

    private fun importText(text: String, w: KnowledgeDb.BulkWriter, base: String) {
        var heading: String? = null
        val blocks = text.replace("\r\n", "\n").split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() }
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue

            // heading markdown
            var body = lines
            if (lines.first().startsWith("#")) {
                heading = lines.first().trimStart('#', ' ').trim()
                body = lines.drop(1)
                if (body.isEmpty()) continue
            }

            // "Judul | isi" per baris
            if (body.all { " | " in it || "|" in it }) {
                for (l in body) {
                    val idx = l.indexOf('|')
                    addChunked(w, l.substring(0, idx), l.substring(idx + 1))
                }
                continue
            }
            // "Judul:" lalu isi di bawahnya
            if (body.size > 1 && body.first().endsWith(":") && body.first().length <= 80) {
                addChunked(w, body.first().trimEnd(':'), body.drop(1).joinToString(" "))
                continue
            }
            val content = body.joinToString(" ")
            val title = heading ?: shortTitle(body.first()).ifBlank { base }
            addChunked(w, title, content)
        }
    }

    // ------------------------------------------------------------------ SQLite

    private fun importSqlite(context: Context, uri: Uri, w: KnowledgeDb.BulkWriter) {
        val tmp = File(context.cacheDir, "import_${System.nanoTime()}.db")
        try {
            (context.contentResolver.openInputStream(uri) ?: error("Tidak bisa membuka file")).use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            val src = SQLiteDatabase.openDatabase(tmp.path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                val all = ArrayList<String>()
                src.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%'",
                    null
                ).use { while (it.moveToNext()) all += it.getString(0) }

                val shadow = Regex("_(segments|segdir|docsize|stat|content|data|idx|config)$")
                val tables = all.filter { t ->
                    val m = shadow.find(t)
                    m == null || !all.contains(t.removeSuffix(m.value))   // buang tabel bayangan FTS
                }

                fun cols(t: String): List<Pair<String, String>> {
                    val out = ArrayList<Pair<String, String>>()
                    src.rawQuery("PRAGMA table_info(${quote(t)})", null).use { c ->
                        while (c.moveToNext()) out += c.getString(1) to (c.getString(2) ?: "").uppercase()
                    }
                    return out
                }

                var importedAny = false
                // Putaran 1: tabel yang kolomnya jelas bernama judul + isi
                for (t in tables) {
                    val cs = cols(t)
                    val ti = cs.firstOrNull { it.first.lowercase() in TITLE_KEYS }?.first
                    val ci = cs.firstOrNull { it.first.lowercase() in CONTENT_KEYS && it.first != ti }?.first
                    if (ti != null && ci != null) {
                        copyTable(src, t, ti, ci, w)
                        importedAny = true
                    }
                }
                // Putaran 2: kalau tak ada yang cocok, pakai dua kolom teks pertama
                if (!importedAny) {
                    for (t in tables) {
                        val texty = cols(t).filter { it.second.isEmpty() || "CHAR" in it.second || "TEXT" in it.second || "CLOB" in it.second }
                        if (texty.size >= 2) {
                            copyTable(src, t, texty[0].first, texty[1].first, w)
                            break
                        }
                    }
                }
            } finally {
                src.close()
            }
        } finally {
            tmp.delete()
        }
    }

    private fun quote(id: String) = "\"" + id.replace("\"", "\"\"") + "\""

    private fun copyTable(src: SQLiteDatabase, table: String, titleCol: String, contentCol: String, w: KnowledgeDb.BulkWriter) {
        src.rawQuery("SELECT ${quote(titleCol)}, ${quote(contentCol)} FROM ${quote(table)}", null).use { c ->
            while (c.moveToNext()) {
                val t = c.getString(0)
                val body = c.getString(1)
                if (t == null || body == null) w.add("", "") else addChunked(w, t, body)
            }
        }
    }
}
