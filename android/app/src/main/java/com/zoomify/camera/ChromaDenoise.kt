package com.zoomify.camera

import android.graphics.Bitmap

/**
 * Removes colour noise (the red/green/blue speckles of a small sensor in dim light) without softening detail:
 * only the colour-difference channels are blurred; brightness, where the detail is, is left untouched.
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
        for (i in 0 until n) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = (77 * r + 150 * g + 29 * b) shr 8
            cb[i] = (b - y).toShort()
            cr[i] = (r - y).toShort()
        }
        val radius = maxOf(2, minOf(w, h) / 900)
        val tmp = ShortArray(n)
        boxBlur(cb, tmp, w, h, radius)
        boxBlur(cr, tmp, w, h, radius)
        for (i in 0 until n) {
            val c = px[i]
            val r0 = (c shr 16) and 0xFF
            val g0 = (c shr 8) and 0xFF
            val b0 = c and 0xFF
            val y = (77 * r0 + 150 * g0 + 29 * b0) shr 8
            val r = (y + cr[i]).coerceIn(0, 255)
            val b = (y + cb[i]).coerceIn(0, 255)
            val g = ((y * 256 - 77 * r - 29 * b) / 150).coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }
        bitmap.setPixels(px, 0, w, 0, 0, w, h)
    }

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
