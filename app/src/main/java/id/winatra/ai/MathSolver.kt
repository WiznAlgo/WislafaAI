package id.winatra.ai

import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.round
import kotlin.math.sin

class MathSolution(
    val text: String,                       // penyelesaian berlangkah
    val point: Pair<Double, Double>?,       // jawaban bila hanya satu titik
    val line: DoubleArray?,                 // [A, B, C] untuk Ax + By + C = 0
    val optionLetter: String?               // huruf pilihan yang cocok (kalau soal pilihan ganda)
)

/**
 * Kalkulator transformasi geometri (tanpa AI, hasil pasti):
 * translasi, refleksi (sumbu / garis / titik), rotasi, dilatasi, matriks transformasi,
 * komposisi beberapa transformasi berurutan, untuk titik, bangun (beberapa titik, termasuk luas) dan garis.
 * Tidak mencakup limit / turunan / integral.
 */
object MathSolver {
    private const val N = "([-+]?\\d+(?:\\.\\d+)?(?:/\\d+)?)"
    private const val PAIR_S = "[\\(\\[]\\s*" + N + "\\s*[,;\\s]\\s*" + N + "\\s*[\\)\\]]"
    private val PAIR = Regex(PAIR_S)
    private val IC = RegexOption.IGNORE_CASE

    private val KEY = Regex(
        "(ditranslasikan|ditranslasi|translasi|digeser|dicerminkan|dicermin|pencerminan|direfleksikan|refleksi|" +
            "dirotasi|rotasi|diputar|perputaran|didilatasikan|didilatasi|dilatasi|diperbesar|diperkecil|matriks)",
        IC
    )
    private val NOTATION = Regex("\\b([RD])\\s*[\\[\\(]\\s*(O|[A-Z]?\\s*" + PAIR_S + ")\\s*,\\s*" + N + "\\s*(?:°|º)?\\s*[\\]\\)]")
    private val STOP = Regex(
        "\\b(?:maka|kemudian|lalu|dilanjutkan|selanjutnya|dan|yang|sehingga|adalah|tentukan|dengan|oleh|terhadap|jika|bila|bayangan|" +
            "ditranslasikan|ditranslasi|translasi|digeser|dicerminkan|dicermin|pencerminan|direfleksikan|refleksi|" +
            "dirotasi|rotasi|diputar|didilatasikan|didilatasi|dilatasi|diperbesar|diperkecil|ditransformasikan|transformasi)\\b|" +
            "[,;?]|\\.\\s|\\.$",
        IC
    )

    private class Tf(val label: String, val a: Double, val b: Double, val c: Double, val d: Double, val tx: Double, val ty: Double) {
        fun x(px: Double, py: Double) = a * px + b * py + tx
        fun y(px: Double, py: Double) = c * px + d * py + ty
    }

    private class Pt(val name: String, val x: Double, val y: Double)

    // ============================================================ API

    fun solve(raw: String, options: List<String> = emptyList()): MathSolution? {
        val text = normalize(raw)
        val consumed = ArrayList<IntRange>()
        val tfs = parseTransforms(text, consumed)
        if (tfs.isEmpty()) return null

        val rest = blank(text, consumed)
        val points = findPoints(rest)
        val lineObj = if (points.isEmpty()) findLine(rest) else null
        val wantsMatrix = text.contains("matriks", ignoreCase = true)

        val sb = StringBuilder("📐 Transformasi geometri\n")
        var optionLetter: String? = null
        var answerPoint: Pair<Double, Double>? = null
        var answerLine: DoubleArray? = null

        // komposisi total (untuk matriks)
        var ca = 1.0; var cb = 0.0; var cc = 0.0; var cd = 1.0; var ctx = 0.0; var cty = 0.0
        for (t in tfs) {
            val na = t.a * ca + t.b * cc
            val nb = t.a * cb + t.b * cd
            val nc = t.c * ca + t.d * cc
            val nd = t.c * cb + t.d * cd
            val ntx = t.a * ctx + t.b * cty + t.tx
            val nty = t.c * ctx + t.d * cty + t.ty
            ca = na; cb = nb; cc = nc; cd = nd; ctx = ntx; cty = nty
        }

        if (points.isNotEmpty()) {
            sb.append("Titik awal: ").append(points.joinToString(", ") { "${it.name}(${fmt(it.x)}, ${fmt(it.y)})" }).append('\n')
            var cur = points.map { it.x to it.y }
            tfs.forEachIndexed { i, tf ->
                val nxt = cur.map { (x, y) -> tf.x(x, y) to tf.y(x, y) }
                sb.append("${i + 1}) ${tf.label}: ")
                sb.append(points.indices.joinToString("; ") { j ->
                    "${points[j].name}(${fmt(cur[j].first)}, ${fmt(cur[j].second)}) → (${fmt(nxt[j].first)}, ${fmt(nxt[j].second)})"
                }).append('\n')
                cur = nxt
            }
            sb.append("Bayangan akhir: ").append(points.indices.joinToString(", ") { j ->
                "${points[j].name}'(${fmt(cur[j].first)}, ${fmt(cur[j].second)})"
            })
            if (points.size == 1) answerPoint = cur[0]

            if (points.size >= 3 && text.contains("luas", ignoreCase = true)) {
                val before = area(points.map { it.x to it.y })
                val after = area(cur)
                sb.append("\nLuas awal = ${fmt(before)}; luas bayangan = ${fmt(after)} (faktor |det| = ${fmt(abs(ca * cd - cb * cc))})")
            }
        } else if (lineObj != null) {
            var l: DoubleArray = lineObj
            sb.append("Garis awal: ").append(fmtLine(l)).append('\n')
            tfs.forEachIndexed { i, tf ->
                l = transformLine(l, tf) ?: return null
                sb.append("${i + 1}) ${tf.label}: ").append(fmtLine(l)).append('\n')
            }
            sb.append("Bayangan akhir: ").append(fmtLine(l))
            answerLine = l
        } else if (wantsMatrix) {
            sb.append("Matriks transformasi gabungan (urut seperti pada soal):\n")
            sb.append("[ ${fmt(ca)}  ${fmt(cb)} ]\n[ ${fmt(cc)}  ${fmt(cd)} ]")
            if (abs(ctx) > 1e-9 || abs(cty) > 1e-9) sb.append("\nVektor translasi total: (${fmt(ctx)}, ${fmt(cty)})")
        } else {
            return null
        }

        if (options.isNotEmpty()) {
            optionLetter = matchOption(options, answerPoint, answerLine)
            if (optionLetter != null) sb.append("\n✅ Jawaban: ").append(optionLetter)
            else if (answerPoint != null || answerLine != null) sb.append("\n(Tidak ada pilihan yang persis cocok — cek ulang soal/pilihan.)")
        }
        return MathSolution(sb.toString(), answerPoint, answerLine, optionLetter)
    }

    // ============================================================ parsing transformasi

    private fun normalize(s: String): String = buildString {
        for (ch in s) append(
            when (ch) {
                '\u2212', '\u2013', '\u2014' -> '-'
                '\u2032', '\u2019' -> '\''
                else -> ch
            }
        )
    }

    private fun blank(text: String, ranges: List<IntRange>): String {
        val sb = StringBuilder(text)
        for (r in ranges) for (i in r.first..minOf(r.last, sb.length - 1)) sb.setCharAt(i, ' ')
        return sb.toString()
    }

    private class Cand(val start: Int, val keyword: String?, val notation: MatchResult?)

    private fun parseTransforms(text: String, consumed: MutableList<IntRange>): List<Tf> {
        val cands = ArrayList<Cand>()
        KEY.findAll(text).forEach { cands += Cand(it.range.first, it.value.lowercase(), null) }
        NOTATION.findAll(text).forEach { cands += Cand(it.range.first, null, it) }
        cands.sortBy { it.start }

        val out = ArrayList<Tf>()
        for ((i, c) in cands.withIndex()) {
            if (c.notation != null) {
                val m: MatchResult = c.notation
                val letter = m.groupValues[1]
                val centerTxt = m.groupValues[2]
                val v = parseNum(m.groupValues[5]) ?: continue
                val center = if (centerTxt.trim().equals("O", true)) 0.0 to 0.0 else {
                    val x = parseNum(m.groupValues[3]) ?: continue
                    val y = parseNum(m.groupValues[4]) ?: continue
                    x to y
                }
                val tf = if (letter == "R") rotation(v, center.first, center.second, false)
                else dilation(v, center.first, center.second)
                tf?.let { out += it; consumed += m.range }
                continue
            }
            val kw = c.keyword!!
            val end = minOf(if (i + 1 < cands.size) cands[i + 1].start else text.length, c.start + 140)
            val clause = text.substring(c.start, end)
            val tf = when {
                kw.contains("translasi") || kw == "digeser" -> parseTranslation(clause, c.start, consumed)
                kw == "matriks" -> parseMatrix(clause, c.start, consumed)
                kw.contains("cermin") || kw.contains("refleksi") -> parseReflection(clause, c.start, consumed)
                kw.contains("rotasi") || kw == "diputar" || kw == "perputaran" -> parseRotation(clause, c.start, consumed)
                else -> parseDilation(clause, c.start, consumed)
            }
            if (tf != null) out += tf
        }
        return out
    }

    private fun parseNum(s: String): Double? {
        val t = s.trim().removePrefix("+")
        return if ("/" in t) {
            val p = t.split("/")
            val a = p[0].toDoubleOrNull() ?: return null
            val b = p[1].toDoubleOrNull() ?: return null
            if (b == 0.0) null else a / b
        } else t.toDoubleOrNull()
    }

    private fun parseTranslation(clause: String, off: Int, consumed: MutableList<IntRange>): Tf? {
        val m = PAIR.find(clause) ?: return null
        val pre = clause.substring(0, m.range.first)
        if (pre.length > 30 || pre.any { it.isDigit() } || pre.contains("titik", true) || pre.contains("bayangan", true)) return null
        val a = parseNum(m.groupValues[1]) ?: return null
        val b = parseNum(m.groupValues[2]) ?: return null
        consumed += (off..off + m.range.last)
        return Tf("Translasi T(${fmt(a)}, ${fmt(b)})", 1.0, 0.0, 0.0, 1.0, a, b)
    }

    private fun parseMatrix(clause: String, off: Int, consumed: MutableList<IntRange>): Tf? {
        val sep = "[\\s,;\\]\\)\\[\\(]+"
        val m = Regex("matriks[^\\d\\[\\(\\-]{0,60}[\\[\\(\\s]*" + N + sep + N + sep + N + sep + N, IC).find(clause) ?: return null
        val v = (1..4).map { parseNum(m.groupValues[it]) ?: return null }
        consumed += (off..off + m.range.last)
        return Tf("Matriks [[${fmt(v[0])}, ${fmt(v[1])}], [${fmt(v[2])}, ${fmt(v[3])}]]", v[0], v[1], v[2], v[3], 0.0, 0.0)
    }

    private fun parseReflection(clause: String, off: Int, consumed: MutableList<IntRange>): Tf? {
        // titik tertentu
        Regex("(?:terhadap|pada|oleh)\\s+titik\\s*(?:[A-Za-z]\\s*)?" + PAIR_S, IC).find(clause)?.let { m ->
            val a = parseNum(m.groupValues[1]) ?: return null
            val b = parseNum(m.groupValues[2]) ?: return null
            consumed += (off + m.range.first..off + m.range.last)
            return Tf("Refleksi terhadap titik (${fmt(a)}, ${fmt(b)})", -1.0, 0.0, 0.0, -1.0, 2 * a, 2 * b)
        }
        Regex("titik\\s*(?:asal|o\\b)", IC).find(clause)?.let { m ->
            consumed += (off + m.range.first..off + m.range.last)
            return Tf("Refleksi terhadap titik asal O(0, 0)", -1.0, 0.0, 0.0, -1.0, 0.0, 0.0)
        }
        Regex("sumbu\\s*[- ]?\\s*([xy])\\b", IC).find(clause)?.let { m ->
            consumed += (off + m.range.first..off + m.range.last)
            val isX = m.groupValues[1].equals("x", true)
            return reflectLine(if (isX) 0.0 else 1.0, if (isX) 1.0 else 0.0, 0.0, if (isX) "sumbu X" else "sumbu Y")
        }
        Regex("garis\\s+(.{1,45})", IC).find(clause)?.let { m ->
            var eq = m.groupValues[1]
            STOP.find(eq)?.let { eq = eq.substring(0, it.range.first) }
            val l = parseLineEq(eq) ?: return null
            val g = m.groups[1]!!
            consumed += (off + m.range.first until off + g.range.first + eq.length)
            return reflectLine(l[0], l[1], l[2], "garis ${fmtLine(l)}")
        }
        return null
    }

    private fun reflectLine(a: Double, b: Double, c: Double, name: String): Tf? {
        val d = a * a + b * b
        if (d == 0.0) return null
        return Tf(
            "Refleksi terhadap $name",
            1 - 2 * a * a / d, -2 * a * b / d, -2 * a * b / d, 1 - 2 * b * b / d,
            -2 * a * c / d, -2 * b * c / d
        )
    }

    private fun centerIn(clause: String, off: Int, consumed: MutableList<IntRange>): Pair<Double, Double> {
        Regex("(?:pusat|berpusat(?:\\s+di)?|terhadap(?:\\s+titik)?)\\s*(?:[A-Za-z]\\s*)?" + PAIR_S, IC).find(clause)?.let { m ->
            val a = parseNum(m.groupValues[1])
            val b = parseNum(m.groupValues[2])
            if (a != null && b != null) {
                consumed += (off + m.range.first..off + m.range.last)
                return a to b
            }
        }
        return 0.0 to 0.0
    }

    private fun parseRotation(clause: String, off: Int, consumed: MutableList<IntRange>): Tf? {
        val am = Regex(N + "\\s*(?:°|º|derajat|deg)", IC).find(clause)
            ?: Regex("(?:sebesar|sudut)\\s*" + N, IC).find(clause) ?: return null
        var angle = parseNum(am.groupValues[1]) ?: return null
        consumed += (off + am.range.first..off + am.range.last)
        val low = clause.lowercase()
        val clockwise = "searah jarum jam" in low && "berlawanan" !in low
        val (cx, cy) = centerIn(clause, off, consumed)
        return rotation(angle, cx, cy, clockwise)
    }

    private fun rotation(angleDeg: Double, cx: Double, cy: Double, clockwise: Boolean): Tf? {
        var deg = if (clockwise) -angleDeg else angleDeg
        val norm = ((deg % 360) + 360) % 360
        val (cs, sn) = when (norm) {
            0.0 -> 1.0 to 0.0
            90.0 -> 0.0 to 1.0
            180.0 -> -1.0 to 0.0
            270.0 -> 0.0 to -1.0
            else -> {
                val r = Math.toRadians(norm)
                cos(r) to sin(r)
            }
        }
        val tx = cx - (cs * cx - sn * cy)
        val ty = cy - (sn * cx + cs * cy)
        val dir = if (deg < 0) "searah jarum jam" else "berlawanan arah jarum jam"
        val pusat = if (cx == 0.0 && cy == 0.0) "O(0, 0)" else "(${fmt(cx)}, ${fmt(cy)})"
        return Tf("Rotasi ${fmt(abs(deg))}° $dir, pusat $pusat", cs, -sn, sn, cs, tx, ty)
    }

    private fun parseDilation(clause: String, off: Int, consumed: MutableList<IntRange>): Tf? {
        val km = Regex("(?:faktor\\s*skala|skala|faktor)\\s*(?:k\\s*=\\s*)?" + N, IC).find(clause)
            ?: Regex("\\bk\\s*=\\s*" + N, IC).find(clause) ?: return null
        val k = parseNum(km.groupValues[1]) ?: return null
        consumed += (off + km.range.first..off + km.range.last)
        val (cx, cy) = centerIn(clause, off, consumed)
        return dilation(k, cx, cy)
    }

    private fun dilation(k: Double, cx: Double, cy: Double): Tf? {
        if (k == 0.0) return null
        val pusat = if (cx == 0.0 && cy == 0.0) "O(0, 0)" else "(${fmt(cx)}, ${fmt(cy)})"
        return Tf("Dilatasi pusat $pusat, faktor skala ${fmt(k)}", k, 0.0, 0.0, k, (1 - k) * cx, (1 - k) * cy)
    }

    // ============================================================ objek: titik & garis

    private fun findPoints(rest: String): List<Pt> {
        val labeled = Regex("([A-Z])(')?\\s*" + PAIR_S).findAll(rest).mapNotNull { m ->
            if (m.groupValues[2].isNotEmpty()) return@mapNotNull null          // A' = bayangan yang diketahui, bukan objek
            val x = parseNum(m.groupValues[3]) ?: return@mapNotNull null
            val y = parseNum(m.groupValues[4]) ?: return@mapNotNull null
            Pt(m.groupValues[1], x, y)
        }.toList()
        if (labeled.isNotEmpty()) return labeled
        return PAIR.findAll(rest).mapIndexedNotNull { i, m ->
            val x = parseNum(m.groupValues[1]) ?: return@mapIndexedNotNull null
            val y = parseNum(m.groupValues[2]) ?: return@mapIndexedNotNull null
            Pt(('A' + i).toString(), x, y)
        }.toList()
    }

    private fun findLine(rest: String): DoubleArray? {
        for (m in Regex("(?:garis|persamaan)\\s+(?:lurus\\s+)?(.{3,45})", IC).findAll(rest)) {
            var eq = m.groupValues[1]
            STOP.find(eq)?.let { eq = eq.substring(0, it.range.first) }
            parseLineEq(eq)?.let { return it }
        }
        return null
    }

    /** "y = 2x + 3", "2x - y + 3 = 0", "x+2y=4" -> [A, B, C] untuk Ax + By + C = 0. */
    private fun parseLineEq(s: String): DoubleArray? {
        val t = s.lowercase().replace(" ", "").replace("*", "")
        if (t.count { it == '=' } != 1 || ('x' !in t && 'y' !in t)) return null
        val parts = t.split("=")
        val l = linExpr(parts[0]) ?: return null
        val r = linExpr(parts[1]) ?: return null
        val a = l[0] - r[0]
        val b = l[1] - r[1]
        val c = l[2] - r[2]
        if (abs(a) < 1e-12 && abs(b) < 1e-12) return null
        return doubleArrayOf(a, b, c)
    }

    private fun linExpr(s: String): DoubleArray? {
        if (s.isEmpty()) return null
        var ax = 0.0; var by = 0.0; var c = 0.0
        var consumedLen = 0
        for (m in Regex("([+-]?)(\\d+(?:\\.\\d+)?(?:/\\d+)?)?([xy])?").findAll(s)) {
            if (m.value.isEmpty()) continue
            consumedLen += m.value.length
            val sign = if (m.groupValues[1] == "-") -1.0 else 1.0
            val coefStr = m.groupValues[2]
            val v = m.groupValues[3]
            if (coefStr.isEmpty() && v.isEmpty()) continue
            val coef = if (coefStr.isEmpty()) 1.0 else (parseNum(coefStr) ?: return null)
            when (v) {
                "x" -> ax += sign * coef
                "y" -> by += sign * coef
                else -> c += sign * coef
            }
        }
        if (consumedLen != s.length) return null
        return doubleArrayOf(ax, by, c)
    }

    private fun transformLine(l: DoubleArray, t: Tf): DoubleArray? {
        val det = t.a * t.d - t.b * t.c
        if (abs(det) < 1e-12) return null
        val ia = t.d / det; val ib = -t.b / det; val ic = -t.c / det; val id = t.a / det
        val hx = -(ia * t.tx + ib * t.ty)
        val hy = -(ic * t.tx + id * t.ty)
        return doubleArrayOf(ia * l[0] + ic * l[1], ib * l[0] + id * l[1], hx * l[0] + hy * l[1] + l[2])
    }

    private fun area(p: List<Pair<Double, Double>>): Double {
        var s = 0.0
        for (i in p.indices) {
            val j = (i + 1) % p.size
            s += p[i].first * p[j].second - p[j].first * p[i].second
        }
        return abs(s) / 2
    }

    // ============================================================ pilihan ganda

    private fun matchOption(options: List<String>, pt: Pair<Double, Double>?, line: DoubleArray?): String? {
        for (o in options) {
            val letter = o.take(1).uppercase()
            val body = normalize(o).replace(Regex("^[A-Ea-e][.)]\\s*"), "")
            if (pt != null) {
                val m = PAIR.find(body) ?: continue
                val x = parseNum(m.groupValues[1]) ?: continue
                val y = parseNum(m.groupValues[2]) ?: continue
                if (abs(x - pt.first) < 1e-4 && abs(y - pt.second) < 1e-4) return letter
            } else if (line != null) {
                val l = parseLineEq(body) ?: continue
                if (sameLine(l, line)) return letter
            }
        }
        return null
    }

    private fun unit(l: DoubleArray): DoubleArray {
        val m = max(max(abs(l[0]), abs(l[1])), 1e-12)
        val sgn = if ((if (abs(l[0]) > 1e-9) l[0] else l[1]) < 0) -1.0 else 1.0
        val s = sgn / m
        return doubleArrayOf(l[0] * s, l[1] * s, l[2] * s)
    }

    private fun sameLine(a: DoubleArray, b: DoubleArray): Boolean {
        val u = unit(a); val v = unit(b)
        return (0..2).all { abs(u[it] - v[it]) < 1e-4 }
    }

    // ============================================================ format

    fun fmt(d: Double): String {
        if (d.isNaN() || d.isInfinite()) return "?"
        val r = round(d)
        if (abs(d - r) < 1e-9) return (if (r == 0.0) 0L else r.toLong()).toString()
        for (den in 2..12) {
            val n = d * den
            if (abs(n - round(n)) < 1e-9) return "${round(n).toLong()}/$den"
        }
        return String.format(Locale.US, "%.4f", d).trimEnd('0').trimEnd('.')
    }

    private fun fmtLine(l: DoubleArray): String {
        // skala ke bilangan bulat bila memungkinkan
        var a = l[0]; var b = l[1]; var c = l[2]
        val smallest = listOf(a, b, c).filter { abs(it) > 1e-9 }.minOfOrNull { abs(it) } ?: 1.0
        a /= smallest; b /= smallest; c /= smallest
        for (mul in 1..1000) {
            if (listOf(a, b, c).all { abs(it * mul - round(it * mul)) < 1e-6 }) {
                a *= mul; b *= mul; c *= mul
                break
            }
        }
        val first = if (abs(a) > 1e-9) a else b
        if (first < 0) { a = -a; b = -b; c = -c }
        val sb = StringBuilder()
        fun term(v: Double, name: String) {
            if (abs(v) < 1e-9) return
            val absStr = if (abs(abs(v) - 1) < 1e-9 && name.isNotEmpty()) "" else fmt(abs(v))
            if (sb.isEmpty()) sb.append(if (v < 0) "-" else "") else sb.append(if (v < 0) " - " else " + ")
            sb.append(absStr).append(name)
        }
        term(a, "x"); term(b, "y"); term(c, "")
        return sb.toString() + " = 0"
    }
}
