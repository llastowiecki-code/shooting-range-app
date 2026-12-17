package pl.tarczalive.core

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** Znacznik trafienia we współrzędnych bieżącego obrazu. */
data class Marker(val x: Double, val y: Double, val r: Double, val series: Int, val auto: Boolean)

data class SeriesTotal(val series: Int, val shots: Int, val points: Int)

/**
 * Stan sesji: znaczniki, bieżąca seria, punktacja. Niezmienny: każda operacja zwraca nową kopię.
 */
data class ShotSession(val markers: List<Marker> = emptyList(), val series: Int = 0) {

    fun nextSeries() = copy(series = series + 1)

    fun undo() = if (markers.isEmpty()) this else copy(markers = markers.dropLast(1))

    fun addHits(hits: List<Hit>) =
        copy(markers = markers + hits.map { Marker(it.x, it.y, it.r, series, auto = true) })

    fun addManual(x: Double, y: Double, r: Double) = copy(markers = markers + Marker(x, y, r, series, auto = false))

    /** Najbliższy znacznik w promieniu [radius] albo null. */
    fun markerAt(x: Double, y: Double, radius: Double): Marker? =
        markers.filter { hypot(it.x - x, it.y - y) <= max(radius, it.r) }
            .minByOrNull { hypot(it.x - x, it.y - y) }

    fun remove(m: Marker) = copy(markers = markers - m)

    /**
     * Przenosi znaczniki do układu nowego obrazu (jak w prototypie): model dopasowania mówi,
     * gdzie piksel nowego obrazu leżał na starym, więc odwracamy go.
     */
    fun remapToNew(result: PairResult): ShotSession {
        if (result.weakAlign) return this
        val a0 = result.affine
        val a = 1 + a0.ax[1]
        val b = a0.ax[2]
        val c = a0.ay[1]
        val d = 1 + a0.ay[2]
        val e = 4 * a0.ax[0]
        val f = 4 * a0.ay[0]
        val det = a * d - b * c
        if (abs(det) <= 0.2) return this
        return copy(markers = markers.map {
            val u = it.x - e
            val v = it.y - f
            it.copy(x = (d * u - b * v) / det, y = (a * v - c * u) / det)
        })
    }

    fun scoreOf(m: Marker, disc: Disc?, blackFrom: Int): Int? = scoreAt(m.x, m.y, m.r, disc, blackFrom)

    /** Podsumowanie serii, od pierwszej do bieżącej (puste serie też, żeby było widać bieżącą). */
    fun totals(disc: Disc?, blackFrom: Int): List<SeriesTotal> = (0..series).map { s ->
        val ms = markers.filter { it.series == s }
        SeriesTotal(s, ms.size, ms.sumOf { scoreOf(it, disc, blackFrom) ?: 0 })
    }
}
