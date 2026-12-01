package com.zoomify.camera

import android.graphics.Bitmap

/**
 * Removes colour noise (the red/green/blue speckles of a small sensor in dim light) without softening detail:
 * the colour-difference channels are blurred, and brightness gets a gentle edge-preserving (sigma) filter that
 * only averages neighbours of nearly the same brightness, so grain smooths out while edges and texture stay sharp.
 */
object ChromaDenoise {
    fun apply(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height
        val n = w * h
        val px = IntArray(n)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        val cb = ShortArray(n)
        val cr = ShortArray(n)
        val ly = ShortArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = (77 * r + 150 * g + 29 * b) shr 8
            ly[i] = y.toShort()
            cb[i] = (b - y).toShort()
            cr[i] = (r - y).toShort()
        }
        val radius = maxOf(2, minOf(w, h) / 900)
        val tmp = ShortArray(n)
        boxBlur(cb, tmp, w, h, radius)
        boxBlur(cr, tmp, w, h, radius)
        sigmaLuma(ly, tmp, w, h)
        for (i in 0 until n) {
            val c = px[i]
            val y = tmp[i].toInt()
            val r = (y + cr[i]).coerceIn(0, 255)
            val b = (y + cb[i]).coerceIn(0, 255)
            val g = ((y * 256 - 77 * r - 29 * b) / 150).coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }
        bitmap.setPixels(px, 0, w, 0, 0, w, h)
    }

    /**
     * Luma grain: each pixel is averaged with the 5×5 neighbours (17 taps) whose brightness is within [THRESHOLD]
     * of its own, weighted by closeness, then blended [STRENGTH] of the way. Result goes into [out].
     */
    private fun sigmaLuma(y: ShortArray, out: ShortArray, w: Int, h: Int) {
        val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1, -2, 0, 2, -2, 2, -2, 0, 2)
        val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1, -2, -2, -2, 0, 0, 2, 2, 2)
        for (row in 0 until h) {
            for (col in 0 until w) {
                val i = row * w + col
                val c = y[i].toInt()
                if (row < 2 || col < 2 || row >= h - 2 || col >= w - 2) { out[i] = c.toShort(); continue }
                var sum = c * THRESHOLD
                var weight = THRESHOLD
                for (k in 0 until 16) {
                    val v = y[i + dy[k] * w + dx[k]].toInt()
                    val wt = THRESHOLD - kotlin.math.abs(v - c)
                    if (wt > 0) { sum += v * wt; weight += wt }
                }
                val smooth = sum / weight
                out[i] = (c + ((smooth - c) * STRENGTH_256 shr 8)).toShort()
            }
        }
    }

    private const val THRESHOLD = 12        // brightness steps (of 255) still treated as grain, not detail
    private const val STRENGTH_256 = 200    // ~0.78 of the way to the smoothed value

    /** Separable box blur (running sums), in place, through [tmp]. */
    private fun boxBlur(a: ShortArray, tmp: ShortArray, w: Int, h: Int, r: Int) {
        val size = 2 * r + 1
        for (y in 0 until h) {
            val row = y * w
            var sum = 0
            for (k in -r..r) sum += a[row + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = (sum / size).toShort()
                sum += a[row + (x + r + 1).coerceAtMost(w - 1)] - a[row + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var sum = 0
            for (k in -r..r) sum += tmp[k.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                a[y * w + x] = (sum / size).toShort()
                sum += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
    }
}
