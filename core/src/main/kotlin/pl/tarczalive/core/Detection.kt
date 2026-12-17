package pl.tarczalive.core

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Algorytm wykrywania przestrzelin przeniesiony 1:1 z prototypu
 * (prototyp-wykrywanie.html, sekcja CORE). Czysty Kotlin, bez Androida.
 * Nazwy funkcji jak w prototypie, żeby łatwo było porównywać.
 *
 * Uwaga o liczbach: prototyp trzyma obrazy w Float32Array, a sumy liczy w double.
 * Tutaj tak samo: obrazy to FloatArray, sumy i współczynniki to Double.
 */

/** Obraz jasności w skali szarości, wiersz po wierszu. */
class Gray(val d: FloatArray, val w: Int, val h: Int)

data class Rect(val x: Int, val y: Int, val w: Int, val h: Int) {
    fun contains(px: Double, py: Double) = px >= x && py >= y && px <= x + w && py <= y + h
}

/** Czarne pole tarczy: środek i półosie w pikselach. */
data class Disc(val cx: Double, val cy: Double, val rx: Double, val ry: Double)

/** Wynik kadrowania: prostokąt nadruku tarczy i jej czarne pole. */
data class Target(val rect: Rect, val disc: Disc)

/** Model przesunięcia: dx = ax[0] + ax[1]*x + ax[2]*y, dy analogicznie. */
class Affine(val ax: DoubleArray, val ay: DoubleArray, val n: Int = 0) {
    fun dx(x: Double, y: Double) = ax[0] + ax[1] * x + ax[2] * y
    fun dy(x: Double, y: Double) = ay[0] + ay[1] * x + ay[2] * y
}

/** Siatka lokalnych przesunięć w pełnej rozdzielczości. */
class Grid(val gw: Int, val gh: Int, val dX: FloatArray, val dY: FloatArray, val ts: Int, val n: Int, val a: Affine)

data class Blob(val x: Double, val y: Double, val area: Int, val r: Double, val score: Double)

data class DetectResult(val items: List<Blob>, val total: Int)

private class TilePt(val x: Double, val y: Double, val dx: Double, val dy: Double, val w: Double)

private fun jsRound(v: Double): Int = floor(v + 0.5).toInt()

fun toGray(rgb: IntArray): FloatArray {
    val g = FloatArray(rgb.size)
    for (i in rgb.indices) {
        val p = rgb[i]
        val r = (p shr 16) and 0xFF
        val gg = (p shr 8) and 0xFF
        val b = p and 0xFF
        g[i] = (0.299 * r + 0.587 * gg + 0.114 * b).toFloat()
    }
    return g
}

fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
    val tmp = FloatArray(w * h)
    val out = FloatArray(w * h)
    for (y in 0 until h) {
        val o = y * w
        var s = 0.0
        var c = 0
        var x = 0
        while (x <= r && x < w) { s += src[o + x]; c++; x++ }
        for (xx in 0 until w) {
            tmp[o + xx] = (s / c).toFloat()
            val a = xx + r + 1
            val b = xx - r
            if (a < w) { s += src[o + a]; c++ }
            if (b >= 0) { s -= src[o + b]; c-- }
        }
    }
    for (x in 0 until w) {
        var s = 0.0
        var c = 0
        var y = 0
        while (y <= r && y < h) { s += tmp[y * w + x]; c++; y++ }
        for (yy in 0 until h) {
            out[yy * w + x] = (s / c).toFloat()
            val a = yy + r + 1
            val b = yy - r
            if (a < h) { s += tmp[a * w + x]; c++ }
            if (b >= 0) { s -= tmp[b * w + x]; c-- }
        }
    }
    return out
}

fun highPass(g: FloatArray, w: Int, h: Int, r: Int): FloatArray {
    val b = boxBlur(g, w, h, r)
    for (i in b.indices) b[i] = g[i] - b[i]
    return b
}

/** Pomniejszenie f razy (średnia z bloków), z odjętą średnią. */
fun downsample(g: FloatArray, w: Int, h: Int, f: Int): Gray {
    val sw = w / f
    val sh = h / f
    val o = FloatArray(sw * sh)
    var mean = 0.0
    for (y in 0 until sh) for (x in 0 until sw) {
        var s = 0.0
        for (j in 0 until f) {
            val p = (y * f + j) * w + x * f
            for (i in 0 until f) s += g[p + i]
        }
        val v = s / (f * f)
        o[y * sw + x] = v.toFloat()
        mean += v
    }
    mean /= (sw * sh).toDouble()
    for (i in o.indices) o[i] = (o[i] - mean).toFloat()
    return Gray(o, sw, sh)
}

/** Zgrubne przesunięcie: piksel (x,y) nowego obrazu odpowiada (x+dx, y+dy) poprzedniego. */
fun coarseShift(a: Gray, b: Gray, rr: Int): IntArray {
    val w = a.w
    val h = a.h
    var best = Double.POSITIVE_INFINITY
    var bx = 0
    var by = 0
    for (dy in -rr..rr) for (dx in -rr..rr) {
        var s = 0.0
        for (y in rr until h - rr) {
            val ob = y * w
            val oa = (y + dy) * w + dx
            for (x in rr until w - rr) s += abs(b.d[ob + x].toDouble() - a.d[oa + x])
        }
        if (s < best) { best = s; bx = dx; by = dy }
    }
    return intArrayOf(bx, by)
}

/** Wykrywanie plam na mapie różnic: próg, spójne składowe, filtr kształtu i rozmiaru, łączenie bliskich. */
fun detect(dm: FloatArray, w: Int, h: Int, thr: Double, minA: Int, maxA: Int, limit: Int): DetectResult {
    val seen = BooleanArray(w * h)
    val out = ArrayList<Blob>()
    var stack = IntArray(1024)
    for (i in dm.indices) {
        if (dm[i] < thr || seen[i]) continue
        var sp = 0
        stack[sp++] = i
        seen[i] = true
        var a = 0
        var sx = 0.0
        var sy = 0.0
        var sv = 0.0
        var xa = w; var xb = 0; var ya = h; var yb = 0
        while (sp > 0) {
            val p = stack[--sp]
            val x = p % w
            val y = (p - x) / w
            a++; sx += x; sy += y; sv += dm[p]
            if (x < xa) xa = x
            if (x > xb) xb = x
            if (y < ya) ya = y
            if (y > yb) yb = y
            for (j in -1..1) {
                val yy = y + j
                if (yy < 0 || yy >= h) continue
                for (k in -1..1) {
                    val xx = x + k
                    if (xx < 0 || xx >= w) continue
                    val q = yy * w + xx
                    if (!seen[q] && dm[q] >= thr) {
                        seen[q] = true
                        if (sp == stack.size) stack = stack.copyOf(stack.size * 2)
                        stack[sp++] = q
                    }
                }
            }
        }
        if (a < minA || a > maxA) continue
        val bw = xb - xa + 1
        val bh = yb - ya + 1
        val lo = max(bw, bh)
        if (lo.toDouble() / min(bw, bh) > 2.4) continue
        if (a.toDouble() / (bw * bh) < 0.35 || (lo > 5 && a.toDouble() / (lo * lo) < 0.3)) continue
        out.add(Blob(sx / a, sy / a, a, sqrt(a / Math.PI), sv))
    }
    val sorted = out.sortedByDescending { it.score }
    val kept = ArrayList<Blob>()
    val md = max(10.0, w / 110.0)
    for (c in sorted) {
        if (kept.none { k -> hypot(k.x - c.x, k.y - c.y) < max(md, 3 * (k.r + c.r)) }) kept.add(c)
    }
    return DetectResult(kept.take(limit), kept.size)
}

private fun tileField(
    a: FloatArray, b: FloatArray, w: Int, h: Int, ts: Int, rr: Int, pred: (Double, Double) -> DoubleArray,
): List<TilePt> {
    val pts = ArrayList<TilePt>()
    val n = 2 * rr + 1
    val sad = FloatArray(n * n)
    var ty = 0
    while (ty + ts <= h) {
        var tx = 0
        while (tx + ts <= w) {
            run tile@{
                var e = 0.0
                for (y in ty until ty + ts) {
                    val o = y * w
                    for (x in tx until tx + ts) e += abs(b[o + x])
                }
                e /= (ts * ts).toDouble()
                if (e < 1.2) return@tile
                val pr = pred(tx + ts / 2.0, ty + ts / 2.0)
                val cx = jsRound(pr[0])
                val cy = jsRound(pr[1])
                if (tx + cx - rr < 0 || ty + cy - rr < 0 || tx + ts + cx + rr > w || ty + ts + cy + rr > h) return@tile
                var best = Double.POSITIVE_INFINITY
                var bi = 0
                for (dy in -rr..rr) for (dx in -rr..rr) {
                    var s = 0.0
                    for (y in ty until ty + ts) {
                        val ob = y * w
                        val oa = (y + cy + dy) * w + cx + dx
                        for (x in tx until tx + ts) s += abs(b[ob + x].toDouble() - a[oa + x])
                    }
                    val i = (dy + rr) * n + dx + rr
                    sad[i] = s.toFloat()
                    if (s < best) { best = s; bi = i }
                }
                val bx = bi % n
                val by = (bi - bx) / n
                if (bx == 0 || by == 0 || bx == n - 1 || by == n - 1) return@tile
                var ox = 0.0
                var oy = 0.0
                var l = sad[bi - 1].toDouble()
                var r = sad[bi + 1].toDouble()
                var den = l - 2 * best + r
                if (den > 0) ox = 0.5 * (l - r) / den
                l = sad[bi - n].toDouble(); r = sad[bi + n].toDouble(); den = l - 2 * best + r
                if (den > 0) oy = 0.5 * (l - r) / den
                val c2 = 2 * best
                val k = minOf(
                    sad[bi - 1] + sad[bi + 1].toDouble() - c2,
                    sad[bi - n] + sad[bi + n].toDouble() - c2,
                    sad[bi - n - 1] + sad[bi + n + 1].toDouble() - c2,
                    sad[bi - n + 1] + sad[bi + n - 1].toDouble() - c2,
                ) / (ts * ts)
                if (k < 0.15) return@tile
                pts.add(TilePt(tx + ts / 2.0, ty + ts / 2.0, cx + bx - rr + ox, cy + by - rr + oy, k))
            }
            tx += ts
        }
        ty += ts
    }
    return pts
}

private fun det3(m: DoubleArray) =
    m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

private fun solve3(mm: DoubleArray, v: DoubleArray): DoubleArray? {
    val d = det3(mm)
    if (abs(d) < 1e-9) return null
    return DoubleArray(3) { c ->
        val m = mm.copyOf()
        m[c] = v[0]; m[3 + c] = v[1]; m[6 + c] = v[2]
        det3(m) / d
    }
}

/** Dopasowanie modelu afinicznego do przesunięć kafelków, z odrzucaniem odstających. */
private fun fitAffine(pts: List<TilePt>): Affine? {
    var use = pts
    var ax: DoubleArray? = null
    var ay: DoubleArray? = null
    repeat(5) {
        if (use.size < 6) return null
        val m = DoubleArray(9)
        val vx = DoubleArray(3)
        val vy = DoubleArray(3)
        for (p in use) {
            val b = doubleArrayOf(1.0, p.x, p.y)
            for (i in 0 until 3) {
                for (j in 0 until 3) m[i * 3 + j] += p.w * b[i] * b[j]
                vx[i] += p.w * b[i] * p.dx
                vy[i] += p.w * b[i] * p.dy
            }
        }
        val sx = solve3(m, vx) ?: return null
        val sy = solve3(m, vy) ?: return null
        ax = sx; ay = sy
        val res = pts.map { p ->
            hypot(sx[0] + sx[1] * p.x + sx[2] * p.y - p.dx, sy[0] + sy[1] * p.x + sy[2] * p.y - p.dy)
        }
        val srt = res.sorted()
        val med = srt[srt.size shr 1]
        val lim = max(0.6, 2.5 * med)
        use = pts.filterIndexed { i, _ -> res[i] <= lim }
    }
    return Affine(ax!!, ay!!, use.size)
}

private fun tileGrid(
    a: FloatArray, b: FloatArray, w: Int, h: Int, ts: Int, rr: Int,
    pred: (Double, Double) -> DoubleArray, lam: Double,
): Triple<Int, Int, Pair<FloatArray, FloatArray>> {
    val gw = w / ts
    val gh = h / ts
    val dX = FloatArray(gw * gh)
    val dY = FloatArray(gw * gh)
    val n = 2 * rr + 1
    val sad = FloatArray(n * n)
    for (gy in 0 until gh) for (gx in 0 until gw) {
        val tx = gx * ts
        val ty = gy * ts
        val gi = gy * gw + gx
        val pr = pred(tx + ts / 2.0, ty + ts / 2.0)
        dX[gi] = pr[0].toFloat()
        dY[gi] = pr[1].toFloat()
        var e = 0.0
        for (y in ty until ty + ts) {
            val o = y * w
            for (x in tx until tx + ts) e += abs(b[o + x])
        }
        if (e / (ts * ts) < 1.2) continue
        val cx = jsRound(pr[0])
        val cy = jsRound(pr[1])
        if (tx + cx - rr < 0 || ty + cy - rr < 0 || tx + ts + cx + rr > w || ty + ts + cy + rr > h) continue
        var best = Double.POSITIVE_INFINITY
        var bi = 0
        for (dy in -rr..rr) for (dx in -rr..rr) {
            var q = 0.0
            for (y in ty until ty + ts) {
                val ob = y * w
                val oa = (y + cy + dy) * w + cx + dx
                for (x in tx until tx + ts) q += abs(b[ob + x].toDouble() - a[oa + x])
            }
            val ex = cx + dx - pr[0]
            val ey = cy + dy - pr[1]
            q += lam * ts * ts * (ex * ex + ey * ey)
            val i = (dy + rr) * n + dx + rr
            sad[i] = q.toFloat()
            if (q < best) { best = q; bi = i }
        }
        val bx = bi % n
        val by = (bi - bx) / n
        var ox = 0.0
        var oy = 0.0
        if (bx > 0 && bx < n - 1) {
            val l = sad[bi - 1].toDouble(); val r = sad[bi + 1].toDouble(); val den = l - 2 * best + r
            if (den > 0) ox = 0.5 * (l - r) / den
        }
        if (by > 0 && by < n - 1) {
            val l = sad[bi - n].toDouble(); val r = sad[bi + n].toDouble(); val den = l - 2 * best + r
            if (den > 0) oy = 0.5 * (l - r) / den
        }
        dX[gi] = (cx + bx - rr + ox).toFloat()
        dY[gi] = (cy + by - rr + oy).toFloat()
    }
    return Triple(gw, gh, dX to dY)
}

private fun half(g: Gray): Gray {
    val w = g.w shr 1
    val h = g.h shr 1
    val o = FloatArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
        val p = 2 * y * g.w + 2 * x
        o[y * w + x] = ((g.d[p].toDouble() + g.d[p + 1] + g.d[p + g.w] + g.d[p + g.w + 1]) / 4).toFloat()
    }
    return Gray(o, w, h)
}

/** Piramida w skalach 1/16, 1/8, 1/4, każdy poziom po filtrze górnoprzepustowym. */
fun buildPyr(gray: FloatArray, w: Int, h: Int): List<Gray> {
    val g4 = downsample(gray, w, h, 4)
    val g8 = half(g4)
    val g16 = half(g8)
    return listOf(g16, g8, g4).map { Gray(highPass(it.d, it.w, it.h, 6), it.w, it.h) }
}

/** Dopasowanie nowego obrazu do bazowego: zgrubnie, afinicznie, potem lokalna siatka. */
fun alignPyr(pp: List<Gray>, pn: List<Gray>): Grid {
    val g = coarseShift(pp[0], pn[0], min(12, min(pp[0].w, pp[0].h) / 5))
    var a = Affine(doubleArrayOf(g[0].toDouble(), 0.0, 0.0), doubleArrayOf(g[1].toDouble(), 0.0, 0.0))
    var n = 0
    val div = intArrayOf(10, 14, 18)
    for (l in 0 until 3) {
        val pa = pp[l]
        val pb = pn[l]
        if (l > 0) a = Affine(
            doubleArrayOf(a.ax[0] * 2, a.ax[1], a.ax[2]),
            doubleArrayOf(a.ay[0] * 2, a.ay[1], a.ay[2]),
            a.n,
        )
        for (it in 0 until 2) {
            val f = a
            val pred = { x: Double, y: Double -> doubleArrayOf(f.dx(x, y), f.dy(x, y)) }
            val ts = max(12, jsRound(pa.w.toDouble() / div[l]))
            val fit = fitAffine(tileField(pa.d, pb.d, pa.w, pa.h, ts, if (it != 0) 2 else 4, pred))
            if (fit != null) { a = fit; n = fit.n }
        }
    }
    val pa = pp[2]
    val pb = pn[2]
    val f = a
    val pred = { x: Double, y: Double -> doubleArrayOf(f.dx(x, y), f.dy(x, y)) }
    val ts = max(12, jsRound(pa.w / 28.0))
    val (gw, gh, d) = tileGrid(pa.d, pb.d, pa.w, pa.h, ts, 3, pred, 0.02)
    val (dX, dY) = d
    for (i in dX.indices) { dX[i] *= 4f; dY[i] *= 4f }
    return Grid(gw, gh, dX, dY, ts * 4, n, a)
}

/** Mapa różnic po dopasowaniu, z tolerancją: minimum różnicy w sąsiedztwie ±tol pikseli. */
fun diffMapField(p: FloatArray, nn: FloatArray, w: Int, h: Int, reg: Rect, g: Grid, tol: Int): FloatArray {
    val dm = FloatArray(w * h)
    val ts = g.ts
    val gw = g.gw
    val gh = g.gh
    val x0 = max(reg.x, 0)
    val x1 = min(reg.x + reg.w, w)
    val y0 = max(reg.y, 0)
    val y1 = min(reg.y + reg.h, h)
    for (y in y0 until y1) {
        val on = y * w
        var fy = y.toDouble() / ts - 0.5
        if (fy < 0) fy = 0.0
        if (fy > gh - 1) fy = (gh - 1).toDouble()
        var iy = floor(fy).toInt()
        if (iy > gh - 2) iy = max(0, gh - 2)
        val wy = if (gh > 1) fy - iy else 0.0
        val r0 = iy * gw
        val r1 = (if (gh > 1) iy + 1 else iy) * gw
        for (x in x0 until x1) {
            var fx = x.toDouble() / ts - 0.5
            if (fx < 0) fx = 0.0
            if (fx > gw - 1) fx = (gw - 1).toDouble()
            var ix = floor(fx).toInt()
            if (ix > gw - 2) ix = max(0, gw - 2)
            val wx = if (gw > 1) fx - ix else 0.0
            val ix1 = if (gw > 1) ix + 1 else ix
            val dx = (g.dX[r0 + ix] * (1 - wx) + g.dX[r0 + ix1] * wx) * (1 - wy) +
                (g.dX[r1 + ix] * (1 - wx) + g.dX[r1 + ix1] * wx) * wy
            val dy = (g.dY[r0 + ix] * (1 - wx) + g.dY[r0 + ix1] * wx) * (1 - wy) +
                (g.dY[r1 + ix] * (1 - wx) + g.dY[r1 + ix1] * wx) * wy
            val px = jsRound(x + dx)
            val py = jsRound(y + dy)
            if (px < tol || py < tol || px >= w - tol || py >= h - tol) continue
            val v = nn[on + x].toDouble()
            var m = abs(v - p[py * w + px])
            if (m > 5) {
                var j = -tol
                while (j <= tol && m > 5) {
                    val o = (py + j) * w + px
                    for (i in -tol..tol) {
                        val dd = abs(v - p[o + i])
                        if (dd < m) m = dd
                    }
                    j++
                }
            }
            dm[on + x] = m.toFloat()
        }
    }
    return dm
}

private class Comp(val id: Int) {
    var a = 0
    var x0 = 0; var x1 = 0; var y0 = 0; var y1 = 0
}

private class Components(val lab: IntArray, val list: List<Comp?>)

private fun components(mask: ByteArray, w: Int, h: Int, v: Byte): Components {
    val lab = IntArray(w * h)
    val list = ArrayList<Comp?>()
    list.add(null)
    var st = IntArray(1024)
    for (i in 0 until w * h) {
        if (mask[i] != v || lab[i] != 0) continue
        val id = list.size
        val c = Comp(id).apply { x0 = w; x1 = 0; y0 = h; y1 = 0 }
        list.add(c)
        var sp = 0
        st[sp++] = i
        lab[i] = id
        while (sp > 0) {
            val p = st[--sp]
            val x = p % w
            val y = (p - x) / w
            c.a++
            if (x < c.x0) c.x0 = x
            if (x > c.x1) c.x1 = x
            if (y < c.y0) c.y0 = y
            if (y > c.y1) c.y1 = y
            if (sp + 4 >= st.size) st = st.copyOf(st.size * 2)
            if (x > 0 && mask[p - 1] == v && lab[p - 1] == 0) { lab[p - 1] = id; st[sp++] = p - 1 }
            if (x < w - 1 && mask[p + 1] == v && lab[p + 1] == 0) { lab[p + 1] = id; st[sp++] = p + 1 }
            if (y > 0 && mask[p - w] == v && lab[p - w] == 0) { lab[p - w] = id; st[sp++] = p - w }
            if (y < h - 1 && mask[p + w] == v && lab[p + w] == 0) { lab[p + w] = id; st[sp++] = p + w }
        }
    }
    return Components(lab, list)
}

/**
 * Szuka tarczy: jasna kartka z ciemnym, okrągłym środkiem.
 * Zwraca prostokąt nadruku i czarne pole w pełnej rozdzielczości albo null.
 */
fun findTarget(gray: FloatArray, w0: Int, h0: Int): Target? {
    val f = max(1, jsRound(max(w0, h0) / 640.0))
    val s = downsample(gray, w0, h0, f)
    val g = s.d
    val w = s.w
    val h = s.h
    val n = w * h
    var mn = Double.POSITIVE_INFINITY
    var mx = Double.NEGATIVE_INFINITY
    for (i in 0 until n) {
        if (g[i] < mn) mn = g[i].toDouble()
        if (g[i] > mx) mx = g[i].toDouble()
    }
    if (mx - mn < 20) return null
    val hist = DoubleArray(256)
    val sc = 255 / (mx - mn)
    for (i in 0 until n) hist[jsRound((g[i] - mn) * sc)]++
    var sum = 0.0
    for (i in 0 until 256) sum += i * hist[i]
    var sb = 0.0
    var wb = 0.0
    var best = 0.0
    var t = 128
    for (i in 0 until 256) {
        wb += hist[i]
        if (wb == 0.0) continue
        val wf = n - wb
        if (wf == 0.0) break
        sb += i * hist[i]
        val d = sb / wb - (sum - sb) / wf
        val v = wb * wf * d * d
        if (v > best) { best = v; t = i }
    }
    val thr = mn + t / sc
    val mask = ByteArray(n)
    for (i in 0 until n) mask[i] = if (g[i] > thr) 1 else 0
    val bC = components(mask, w, h, 1)
    val dC = components(mask, w, h, 0)
    var pickC: Comp? = null
    var pickP: Comp? = null
    var pa = 0
    for (c in dC.list) {
        if (c == null) continue
        val bw = c.x1 - c.x0 + 1
        val bh = c.y1 - c.y0 + 1
        val ar = bw.toDouble() / bh
        val fill = c.a.toDouble() / (bw * bh)
        if (c.a < n * 0.002 || c.a <= pa || ar < 0.7 || ar > 1.45 || fill < 0.6 || fill > 0.92) continue
        if (c.x0 < 2 || c.y0 < 2 || c.x1 > w - 3 || c.y1 > h - 3) continue
        val my = (c.y0 + c.y1) shr 1
        val mxx = (c.x0 + c.x1) shr 1
        val ids = intArrayOf(
            bC.lab[my * w + c.x0 - 2], bC.lab[my * w + c.x1 + 2],
            bC.lab[(c.y0 - 2) * w + mxx], bC.lab[(c.y1 + 2) * w + mxx],
        )
        val id = ids[0]
        if (id == 0 || ids.any { it != id }) continue
        val p = bC.list[id]!!
        if (p.x0 > c.x0 || p.x1 < c.x1 || p.y0 > c.y0 || p.y1 < c.y1) continue
        pickC = c; pickP = p; pa = c.a
    }
    if (pickC == null || pickP == null) return null
    val p = pickP
    val pw = p.x1 - p.x0 + 1
    val ph = p.y1 - p.y0 + 1
    var x0 = p.x0 + jsRound(pw * 0.03)
    var x1 = p.x1 - jsRound(pw * 0.03)
    var y0 = p.y0 + jsRound(ph * 0.03)
    var y1 = p.y1 - jsRound(ph * 0.03)
    val hp = highPass(g, w, h, 4)
    val cx = DoubleArray(w)
    val cy = DoubleArray(h)
    var tot = 0
    for (y in y0..y1) for (x in x0..x1) if (hp[y * w + x] < -6) { cx[x]++; cy[y]++; tot++ }
    if (tot > 50) {
        fun cut(arr: DoubleArray, a: Int, b: Int): IntArray {
            var lo = a
            var hi = b
            var acc = 0.0
            for (i in a..b) { acc += arr[i]; if (acc >= tot * 0.004) { lo = i; break } }
            acc = 0.0
            for (i in b downTo a) { acc += arr[i]; if (acc >= tot * 0.004) { hi = i; break } }
            return intArrayOf(lo, hi)
        }
        val xs = cut(cx, x0, x1)
        val ys = cut(cy, y0, y1)
        if ((xs[1] - xs[0]).toDouble() * (ys[1] - ys[0]) > 0.2 * pw * ph) {
            val px = jsRound((xs[1] - xs[0]) * 0.03) + 2
            val py = jsRound((ys[1] - ys[0]) * 0.03) + 2
            x0 = max(p.x0, xs[0] - px); x1 = min(p.x1, xs[1] + px)
            y0 = max(p.y0, ys[0] - py); y1 = min(p.y1, ys[1] + py)
        }
    }
    val rect = Rect(x0 * f, y0 * f, min(w0 - x0 * f, (x1 - x0 + 1) * f), min(h0 - y0 * f, (y1 - y0 + 1) * f))
    val c = pickC
    val disc = Disc(
        (c.x0 + c.x1 + 1) / 2.0 * f, (c.y0 + c.y1 + 1) / 2.0 * f,
        (c.x1 - c.x0 + 1) / 2.0 * f, (c.y1 - c.y0 + 1) / 2.0 * f,
    )
    if (rect.w < w0 * 0.1 || rect.h < h0 * 0.08) return null
    return Target(rect, disc)
}

/**
 * Punktacja: odległość od środka w szerokościach pierścienia (równe odstępy).
 * Przestrzelina dotykająca linii wyższego pierścienia dostaje wyższą wartość.
 * blackFrom: od którego pierścienia zaczyna się czarne pole.
 */
fun scoreAt(x: Double, y: Double, r: Double, g: Disc?, blackFrom: Int = 7): Int? {
    if (g == null) return null
    val n = 11 - blackFrom
    val dx = (x - g.cx) / g.rx
    val dy = (y - g.cy) / g.ry
    val d = sqrt(dx * dx + dy * dy) * n - r / ((g.rx + g.ry) / 2 / n)
    val sc = 10 - floor(max(0.0, d)).toInt()
    return if (sc < 1) 0 else sc
}
