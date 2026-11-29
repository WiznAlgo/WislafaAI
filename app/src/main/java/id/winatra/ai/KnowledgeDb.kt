package id.winatra.ai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Knowledge(val id: Long, val title: String, val content: String)
data class Hit(val item: Knowledge, val score: Double)
data class MemoryItem(val role: String, val text: String)

/**
 * SQLite tunggal untuk:
 *  - tabel `knowledge` : pengetahuan yang diajarkan user
 *  - tabel `memory`    : riwayat tanya-jawab (memori percakapan)
 */
class KnowledgeDb private constructor(context: Context) :
    SQLiteOpenHelper(context, "winatra.db", null, 2) {

    /** Indeks pencarian teks penuh (FTS4). Kalau HP tidak mendukung, otomatis pakai pencarian biasa. */
    private val ftsOk: Boolean by lazy {
        try {
            readableDatabase.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='knowledge_fts'", null
            ).use { it.moveToFirst() }
        } catch (_: Exception) {
            false
        }
    }

    private fun createFts(db: SQLiteDatabase) {
        try {
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS knowledge_fts USING fts4(title, content, tokenize=unicode61)")
        } catch (_: Exception) {
            // tidak didukung: abaikan, pencarian jatuh ke pemindaian biasa
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE knowledge(id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "title TEXT NOT NULL, content TEXT NOT NULL, created_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE memory(id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "role TEXT NOT NULL, text TEXT NOT NULL, created_at INTEGER NOT NULL)"
        )
        createFts(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createFts(db)
            try {
                db.execSQL("INSERT INTO knowledge_fts(docid, title, content) SELECT id, title, content FROM knowledge")
            } catch (_: Exception) {
            }
        }
    }

    // ---------- Knowledge ----------

    fun addKnowledge(title: String, content: String): Long {
        val cv = ContentValues().apply {
            put("title", title.trim())
            put("content", content.trim())
            put("created_at", System.currentTimeMillis())
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = db.insert("knowledge", null, cv)
            if (id > 0 && ftsOk) {
                db.execSQL(
                    "INSERT INTO knowledge_fts(docid, title, content) VALUES (?,?,?)",
                    arrayOf<Any>(id, title.trim(), content.trim())
                )
            }
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    fun countKnowledge(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM knowledge", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun listKnowledge(limit: Int = 300): List<Knowledge> {
        val out = ArrayList<Knowledge>()
        readableDatabase.rawQuery(
            "SELECT id, title, content FROM knowledge ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out += Knowledge(c.getLong(0), c.getString(1), c.getString(2))
        }
        return out
    }

    fun deleteKnowledge(id: Long) {
        val db = writableDatabase
        db.delete("knowledge", "id = ?", arrayOf(id.toString()))
        if (ftsOk) db.delete("knowledge_fts", "docid = ?", arrayOf(id.toString()))
    }

    fun clearKnowledge() {
        val db = writableDatabase
        db.delete("knowledge", null, null)
        if (ftsOk) db.delete("knowledge_fts", null, null)
    }

    /** Penulis massal: semua dalam satu transaksi, duplikat (judul + isi sama) dilewati. */
    inner class BulkWriter {
        private val db = writableDatabase
        private val seen = HashSet<String>()
        private val stmt = db.compileStatement("INSERT INTO knowledge(title, content, created_at) VALUES (?,?,?)")
        private val ftsStmt = if (ftsOk) db.compileStatement(
            "INSERT INTO knowledge_fts(docid, title, content) VALUES (?,?,?)"
        ) else null
        private var open = true
        var added = 0
            private set
        var skipped = 0
            private set

        init {
            db.beginTransaction()
            db.rawQuery("SELECT title, content FROM knowledge", null).use { c ->
                while (c.moveToNext()) seen.add(key(c.getString(0), c.getString(1)))
            }
        }

        private fun key(t: String, c: String) = t.lowercase() + "\u0000" + c.hashCode()

        fun add(title: String, content: String) {
            val t = title.trim()
            val c = content.trim()
            if (t.isEmpty() || c.isEmpty() || !seen.add(key(t, c))) {
                skipped++
                return
            }
            stmt.clearBindings()
            stmt.bindString(1, t)
            stmt.bindString(2, c)
            stmt.bindLong(3, System.currentTimeMillis())
            val id = stmt.executeInsert()
            ftsStmt?.let {
                it.clearBindings()
                it.bindLong(1, id)
                it.bindString(2, t)
                it.bindString(3, c)
                it.executeInsert()
            }
            added++
        }

        fun finish() {
            if (!open) return
            open = false
            db.setTransactionSuccessful()
            db.endTransaction()
            stmt.close()
            ftsStmt?.close()
        }

        fun abort() {
            if (!open) return
            open = false
            db.endTransaction()          // tanpa setTransactionSuccessful -> semua dibatalkan
            stmt.close()
            ftsStmt?.close()
        }
    }

    fun beginBulk(): BulkWriter = BulkWriter()

    /** Kandidat dari indeks FTS (cepat walau ribuan entri); kalau tak tersedia, baca semua baris. */
    private fun candidates(qt: List<String>): List<Knowledge> {
        val out = ArrayList<Knowledge>()
        if (ftsOk) {
            try {
                val match = qt.distinct().take(12).joinToString(" OR ") { "$it*" }
                readableDatabase.rawQuery(
                    "SELECT knowledge.id, knowledge.title, knowledge.content FROM knowledge_fts " +
                        "JOIN knowledge ON knowledge.id = knowledge_fts.docid " +
                        "WHERE knowledge_fts MATCH ? LIMIT 200",
                    arrayOf(match)
                ).use { c ->
                    while (c.moveToNext()) out += Knowledge(c.getLong(0), c.getString(1), c.getString(2))
                }
                return out
            } catch (_: Exception) {
                out.clear()
            }
        }
        readableDatabase.rawQuery("SELECT id, title, content FROM knowledge", null).use { c ->
            while (c.moveToNext()) out += Knowledge(c.getLong(0), c.getString(1), c.getString(2))
        }
        return out
    }

    /** Pencarian: kandidat dari FTS, lalu diberi skor (judul bobot lebih besar dari isi). */
    fun search(query: String, limit: Int = 3, minScore: Double = 2.0): List<Hit> {
        val qt = Text.tokens(query)
        if (qt.isEmpty()) return emptyList()
        val hits = ArrayList<Hit>()
        for (k in candidates(qt)) {
            val titleTokens = Text.tokens(k.title).toSet()
            val contentTokens = Text.tokens(k.content).toSet()
            var score = 0.0
            for (t in qt) {
                score += when {
                    t in titleTokens -> 3.0
                    titleTokens.any { it.startsWith(t) || t.startsWith(it) } -> 1.5
                    else -> 0.0
                }
                if (t in contentTokens) score += 1.0
            }
            if (score >= minScore) hits += Hit(k, score)
        }
        return hits.sortedByDescending { it.score }.take(limit)
    }

    // ---------- Memory ----------

    fun addMemory(role: String, text: String) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("role", role)
            put("text", text)
            put("created_at", System.currentTimeMillis())
        }
        db.insert("memory", null, cv)
        // simpan maksimal 200 baris terakhir
        db.execSQL("DELETE FROM memory WHERE id NOT IN (SELECT id FROM memory ORDER BY id DESC LIMIT 200)")
    }

    /** Urutan lama -> baru. */
    fun recentMemory(n: Int): List<MemoryItem> {
        val out = ArrayList<MemoryItem>()
        readableDatabase.rawQuery(
            "SELECT role, text FROM memory ORDER BY id DESC LIMIT ?", arrayOf(n.toString())
        ).use { c -> while (c.moveToNext()) out += MemoryItem(c.getString(0), c.getString(1)) }
        return out.reversed()
    }

    fun clearMemory() {
        writableDatabase.delete("memory", null, null)
    }

    companion object {
        @Volatile private var instance: KnowledgeDb? = null
        fun get(context: Context): KnowledgeDb =
            instance ?: synchronized(this) {
                instance ?: KnowledgeDb(context.applicationContext).also { instance = it }
            }
    }
}
