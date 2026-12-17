package pl.tarczalive.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ShotSessionTest {
    private val disc = Disc(500.0, 500.0, 100.0, 100.0) // czarne pole od 7: 4 pierścienie po 25 px

    @Test
    fun seriesAndTotals() {
        var s = ShotSession()
        s = s.addHits(listOf(Hit(500.0, 500.0, 2.0, 12, null), Hit(500.0, 580.0, 2.0, 12, null)))
        s = s.nextSeries().addManual(500.0, 640.0, 2.0)
        val t = s.totals(disc, 7)
        assertEquals(listOf(SeriesTotal(0, 2, 10 + 7), SeriesTotal(1, 1, 5)), t)
        s = s.undo()
        assertEquals(SeriesTotal(1, 0, 0), s.totals(disc, 7)[1])
    }

    @Test
    fun tapRemovesNearestMarker() {
        val s = ShotSession().addManual(100.0, 100.0, 3.0).addManual(130.0, 100.0, 3.0)
        val m = s.markerAt(126.0, 101.0, 10.0)!!
        assertEquals(130.0, m.x)
        assertEquals(1, s.remove(m).markers.size)
        assertNull(s.markerAt(300.0, 300.0, 10.0))
    }

    @Test
    fun remapShiftsMarkers() {
        // Nowy obraz przesunięty: piksel (x,y) nowego = (x+8, y-4) starego. W skali 1/4: 2 i -1.
        val r = PairResult(emptyList(), 0, 50, null, Affine(doubleArrayOf(2.0, 0.0, 0.0), doubleArrayOf(-1.0, 0.0, 0.0)))
        val s = ShotSession().addManual(108.0, 96.0, 3.0).remapToNew(r)
        assertEquals(100.0, s.markers[0].x, 1e-9)
        assertEquals(100.0, s.markers[0].y, 1e-9)
    }
}
