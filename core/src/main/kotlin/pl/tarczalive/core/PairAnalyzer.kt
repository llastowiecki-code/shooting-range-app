package pl.tarczalive.core

import kotlin.math.max
import kotlin.math.roundToInt

/** Parametry wykrywania (startowe wartości z prototypu, tolerancja 1 px dla telefonu na uchwycie). */
data class DetectParams(
    val thr: Double = 14.0,
    val minArea: Int = 8,
    val tol: Int = 1,
    val blackFrom: Int = 7,
    val limit: Int = 40,
    /**
     * Gdy znamy czarne pole: odrzuć wykrycia dalej niż ringMargin × promień pierścienia 1.
     * Usuwa fałszywe kółka na palcach, stole, tabelce wyników i krawędzi kartki.
     * null = bez tego filtra (zachowanie prototypu).
     */
    val ringMargin: Double? = 1.1,
)

/** Obraz przygotowany do porównań: piramida, filtr górnoprzepustowy i znaleziona tarcza. */
class PreparedFrame(val w: Int, val h: Int, val pyr: List<Gray>, val hp: FloatArray, val target: Target?)

data class Hit(val x: Double, val y: Double, val r: Double, val area: Int, val score: Int?)

data class PairResult(
    /** Nowe trafienia w kadrze tarczy (współrzędne nowego obrazu). */
    val hits: List<Hit>,
    /** Wszystkich plam przed przycięciem do limitu: dużo = coś nie tak (ruch, światło). */
    val totalBlobs: Int,
    /** Ile kafelków zgodziło się co do dopasowania; mniej niż 6 = słabe dopasowanie. */
    val alignTiles: Int,
    val target: Target?,
    /** Dopasowanie nowy -> baza (w skali 1/4), do przeniesienia starych znaczników. */
    val affine: Affine,
) {
    val weakAlign get() = alignTiles < 6
}

/** Porównanie pary obrazów "baza" i "nowy", jak w prototypie (addPhoto + runDetect). */
object PairAnalyzer {
    fun prepare(gray: FloatArray, w: Int, h: Int): PreparedFrame =
        PreparedFrame(w, h, buildPyr(gray, w, h), highPass(gray, w, h, 12), runCatching { findTarget(gray, w, h) }.getOrNull())

    /**
     * roi: prostokąt do analizy. Domyślnie tarcza znaleziona na nowym obrazie, a gdy jej nie ma, cały kadr.
     */
    fun compare(base: PreparedFrame, next: PreparedFrame, params: DetectParams = DetectParams(), roi: Rect? = null): PairResult {
        require(base.w == next.w && base.h == next.h) { "Obrazy mają różne rozmiary" }
        val w = next.w
        val h = next.h
        val reg = roi ?: next.target?.rect ?: Rect(0, 0, w, h)
        val grid = alignPyr(base.pyr, next.pyr)
        val dm = diffMapField(base.hp, next.hp, w, h, reg, grid, params.tol)
        val maxA = max(400, (w.toDouble() * w * 0.0004).roundToInt())
        val res = detect(dm, w, h, params.thr, params.minArea, maxA, params.limit)
        val disc = next.target?.disc
        val outer = params.ringMargin?.let { 10.0 / (11 - params.blackFrom) * it }
        val hits = res.items.filter { reg.contains(it.x, it.y) }
            .filter { b -> disc == null || outer == null || discDistance(b.x, b.y, disc) <= outer }
            .map { Hit(it.x, it.y, it.r, it.area, scoreAt(it.x, it.y, it.r, disc, params.blackFrom)) }
        return PairResult(hits, res.total, grid.n, next.target, grid.a)
    }
}

/** Odległość od środka tarczy w promieniach czarnego pola. */
fun discDistance(x: Double, y: Double, d: Disc): Double {
    val dx = (x - d.cx) / d.rx
    val dy = (y - d.cy) / d.ry
    return kotlin.math.sqrt(dx * dx + dy * dy)
}
