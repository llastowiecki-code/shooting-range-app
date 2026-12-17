package pl.tarczalive.core

import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Dane: dwa zdjęcia tarczy z ręki (przed i po dorysowaniu 5 kropek), pomniejszone do 3200 px
 * jak w prototypie. ref.txt to wynik prototypu JS na tych samych pikselach.
 */
class PairAnalyzerTest {
    companion object {
        private fun load(name: String): Triple<FloatArray, Int, Int> {
            val img = ImageIO.read(PairAnalyzerTest::class.java.getResource("/$name")!!)
            val w = img.width
            val h = img.height
            val rgb = img.getRGB(0, 0, w, h, null, 0, w)
            return Triple(toGray(rgb), w, h)
        }

        val base: PreparedFrame by lazy { load("przed.png").let { (g, w, h) -> PairAnalyzer.prepare(g, w, h) } }
        val next: PreparedFrame by lazy { load("po.png").let { (g, w, h) -> PairAnalyzer.prepare(g, w, h) } }
        val ref: List<List<String>> by lazy {
            PairAnalyzerTest::class.java.getResource("/ref.txt")!!.readText().lines().filter { it.isNotBlank() }.map { it.split(" ") }
        }

        /** Środki 5 dorysowanych kropek na zdjęciu "po" (sprawdzone ręcznie). */
        val dots = listOf(1102.0 to 1075.0, 439.0 to 1416.0, 631.0 to 1664.0, 874.0 to 1740.0, 931.0 to 1838.0)
    }

    private fun near(a: Double, b: Double, eps: Double = 1e-3) = abs(a - b) <= eps

    @Test
    fun targetMatchesPrototype() {
        val t = assertNotNull(next.target)
        val r = ref.first { it[0] == "target" }.drop(1).map { it.toDouble() }
        assertEquals(listOf(r[0], r[1], r[2], r[3]).map { it.toInt() }, listOf(t.rect.x, t.rect.y, t.rect.w, t.rect.h))
        assertTrue(near(t.disc.cx, r[4]) && near(t.disc.cy, r[5]) && near(t.disc.rx, r[6]) && near(t.disc.ry, r[7]))
    }

    private fun check(tol: Int) {
        val res = PairAnalyzer.compare(base, next, DetectParams(tol = tol, ringMargin = null))
        val tag = "tol$tol"
        val expected = ref.filter { it[0] == tag && it[1] == "hit" }
        val total = ref.first { it[0] == tag && it[1] == "total" }[2].toInt()
        println("$tag: wykryto ${res.hits.size} (wszystkich plam ${res.totalBlobs}), kafelki dopasowania ${res.alignTiles}")
        res.hits.forEach { println("  x=%.1f y=%.1f pole=%d pkt=%s".format(it.x, it.y, it.area, it.score)) }

        // 1) Zgodność z prototypem.
        assertEquals(ref.first { it[0] == "align" }[1].toInt(), res.alignTiles, "kafelki dopasowania")
        assertEquals(total, res.totalBlobs, "liczba plam")
        assertEquals(expected.size, res.hits.size, "liczba trafień")
        for ((e, h) in expected.zip(res.hits)) {
            assertTrue(near(e[2].toDouble(), h.x, 0.01) && near(e[3].toDouble(), h.y, 0.01), "pozycja $e vs $h")
            assertEquals(e[5].toInt(), h.area)
            assertEquals(e[6], h.score.toString())
        }
        // 2) Wszystkie 5 kropek znalezione.
        for ((dx, dy) in dots) {
            assertTrue(res.hits.any { hypot(it.x - dx, it.y - dy) < 12 }, "brak kropki ($dx, $dy)")
        }
        val falsePos = res.hits.count { h -> dots.none { (dx, dy) -> hypot(h.x - dx, h.y - dy) < 12 } }
        println("$tag: fałszywych wykryć $falsePos")
    }

    @Test fun tolerance3MatchesPrototype() = check(3)
    @Test fun tolerance1MatchesPrototype() = check(1)

    @Test
    fun ringFilterDropsHitsOutsideRings() {
        val all = PairAnalyzer.compare(base, next, DetectParams(tol = 3, ringMargin = null)).hits
        val inRings = PairAnalyzer.compare(base, next, DetectParams(tol = 3)).hits
        val disc = next.target!!.disc
        println("filtr pierścieni: ${all.size} -> ${inRings.size}")
        assertTrue(inRings.size < all.size)
        assertTrue(inRings.all { discDistance(it.x, it.y, disc) <= 2.75 })
        // Kropki w pierścieniach zostają.
        for ((dx, dy) in dots.drop(1)) assertTrue(inRings.any { hypot(it.x - dx, it.y - dy) < 12 }, "brak ($dx,$dy)")
    }
}
