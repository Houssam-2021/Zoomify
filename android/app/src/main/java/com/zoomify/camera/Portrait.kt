package com.zoomify.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt


/** Portrait settings for one photo. */
data class PortraitSettings(val auto: Boolean, val focus: Float, val strength: Float)

/** A person mask for an upright picture: [values] 0..1, row by row from the top. */
class SegmentMask(val width: Int, val height: Int, val values: FloatArray)

/** Finds people in an upright picture. MegaCam Lab uses ML Kit; other builds have none (see SegmenterFactory). */
interface PortraitSegmenter {
    /** Blocking; call off the main and GL threads. */
    fun segment(upright: Bitmap): SegmentMask?
    fun close()
}

/**
 * Shared by the live preview / video and the photo path: turning pictures upright for the segmenter, and the
 * pseudo-depth used for the blur (person near, background far and a little nearer towards the ground).
 */
object PortraitMask {
    const val SUBJECT_DEPTH = 0.15f

    /** Background depth at [up] (0 = bottom of the picture as viewed, 1 = top). */
    fun backgroundDepth(up: Float): Float {
        val t = up.coerceIn(0f, 1f)
        return 0.62f + 0.38f * (t * t * (3 - 2 * t))
    }

    fun smoothstep(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /**
     * GL read-back pixels (RGBA, bottom row first) -> person mask in the same layout (bottom row first), ready to
     * upload as a texture. [rotation] is how the buffer is turned from upright (0, 1 = 90°, 2 = 180°, -1 = 270°).
     */
    fun segmentGlPixels(seg: PortraitSegmenter, pixels: ByteBuffer, w: Int, h: Int, rotation: Int): FloatArray? {
        val argb = IntArray(w * h)
        pixels.position(0)
        for (glRow in 0 until h) {
            val y = h - 1 - glRow   // bitmap rows run from the top
            for (x in 0 until w) {
                val r = pixels.get().toInt() and 0xFF
                val g = pixels.get().toInt() and 0xFF
                val b = pixels.get().toInt() and 0xFF
                pixels.get()
                argb[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bitmap = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
        val degrees = when (rotation) { 1 -> 90; 2 -> 180; -1 -> 270; else -> 0 }
        val mask = segmentRotated(seg, bitmap, degrees) ?: return null
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) out[(h - 1 - y) * w + x] = mask[y * w + x]
        return out
    }

    /**
     * Segments [bitmap] after turning it clockwise by [degrees] (to make it upright) and returns the mask in the
     * bitmap's own layout (w x h, rows from the top), or null.
     */
    fun segmentRotated(seg: PortraitSegmenter, bitmap: Bitmap, degrees: Int): FloatArray? {
        val w = bitmap.width
        val h = bitmap.height
        val upright = if (degrees == 0) bitmap else
            Bitmap.createBitmap(bitmap, 0, 0, w, h, Matrix().apply { postRotate(degrees.toFloat()) }, true)
        val m = seg.segment(upright) ?: return null
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            // Where pixel (x, y) lands after the clockwise turn.
            val (ux, uy, uw, uh) = when (degrees) {
                90 -> intArrayOf(h - 1 - y, x, h, w)
                180 -> intArrayOf(w - 1 - x, h - 1 - y, w, h)
                270 -> intArrayOf(y, w - 1 - x, h, w)
                else -> intArrayOf(x, y, w, h)
            }
            val mx = (ux * m.width / uw).coerceIn(0, m.width - 1)
            val my = (uy * m.height / uh).coerceIn(0, m.height - 1)
            out[y * w + x] = m.values[my * m.width + mx]
        }
        return out
    }
}

/**
 * Portrait blur for full-resolution photos, matching the live preview: the subject mask is snapped to the photo's
 * own edges, the lens blur is gathered on a ~1024 px copy (blur-weighted, so the sharp subject never leaks into it),
 * and it is blended into the full-size photo with colour-guided upsampling so the outline stays crisp.
 */
object PortraitPhoto {
    /**
     * [orientation]: clockwise degrees that make the stored pixels upright (EXIF). [focus]: 0 = subject .. 1 = far.
     * Returns false (photo unchanged) when Auto found no subject.
     */
    fun apply(bitmap: Bitmap, orientation: Int, seg: PortraitSegmenter, auto: Boolean, focus: Float, strength: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val scale = 1024f / max(w, h)
        val sw = max(16, (w * scale).toInt())
        val sh = max(16, (h * scale).toInt())
        val small = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
        val rawMask = PortraitMask.segmentRotated(seg, small, orientation) ?: return false
        val covered = rawMask.count { it > 0.5f }.toFloat() / rawMask.size
        if (auto && covered < 0.008f) { small.recycle(); return false }
        val presence = if (auto) PortraitMask.smoothstep(0.008f, 0.035f, covered) else 1f
        val focusDepth = if (auto) PortraitMask.SUBJECT_DEPTH else PortraitMask.SUBJECT_DEPTH + (1 - PortraitMask.SUBJECT_DEPTH) * focus
        val maxRadius = strength * presence * 0.035f * min(sw, sh)
        if (maxRadius < 0.5f) { small.recycle(); return false }

        val src = IntArray(sw * sh)
        small.getPixels(src, 0, sw, 0, 0, sw, sh)
        small.recycle()
        val mask = refineMask(rawMask, src, sw, sh)

        // Blur radius (px of the small copy) per small pixel.
        val coc = FloatArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            val up = when (orientation) {
                90 -> 1f - x.toFloat() / sw
                180 -> y.toFloat() / sh
                270 -> x.toFloat() / sw
                else -> 1f - y.toFloat() / sh
            }
            val subject = PortraitMask.smoothstep(0.38f, 0.62f, mask[y * sw + x])
            val d = PortraitMask.backgroundDepth(up) * (1 - subject) + PortraitMask.SUBJECT_DEPTH * subject
            coc[y * sw + x] = (kotlin.math.abs(d - focusDepth) * 1.6f).coerceIn(0f, 1f) * maxRadius
        }

        // Lens blur on the small copy: samples weighted by their own blur, so in-focus pixels don't spread.
        val taps = 64
        val ox = FloatArray(taps); val oy = FloatArray(taps); val rad = FloatArray(taps)
        for (i in 0 until taps) {
            val fi = i + 0.5f
            rad[i] = sqrt(fi / taps)
            val a = fi * 2.39996323f
            ox[i] = cos(a); oy[i] = sin(a)
        }
        val blurred = IntArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            val i0 = y * sw + x
            val r0 = coc[i0]
            if (r0 < 0.5f) { blurred[i0] = src[i0]; continue }
            var ar = 0f; var ag = 0f; var ab = 0f; var total = 0f
            for (k in 0 until taps) {
                val r = rad[k] * r0
                val sx = (x + ox[k] * r).toInt().coerceIn(0, sw - 1)
                val sy = (y + oy[k] * r).toInt().coerceIn(0, sh - 1)
                val j = sy * sw + sx
                val reach = (coc[j] - r + 1.5f).coerceIn(0f, 1f)
                val spread = max(PortraitMask.smoothstep(0f, 0.2f * maxRadius, coc[j]), 0.004f)
                var wgt = reach * spread
                if (wgt <= 0f) continue
                val c = src[j]
                val cr = ((c shr 16) and 0xFF) / 255f
                val cg = ((c shr 8) and 0xFF) / 255f
                val cb = (c and 0xFF) / 255f
                val l = 0.299f * cr + 0.587f * cg + 0.114f * cb
                wgt *= 1f + 5f * PortraitMask.smoothstep(0.72f, 1f, l)
                ar += cr * wgt; ag += cg * wgt; ab += cb * wgt; total += wgt
            }
            blurred[i0] = if (total > 0.0001f) {
                (0xFF shl 24) or ((ar / total * 255f).toInt().coerceIn(0, 255) shl 16) or
                    ((ag / total * 255f).toInt().coerceIn(0, 255) shl 8) or (ab / total * 255f).toInt().coerceIn(0, 255)
            } else src[i0]
        }

        // Blend into the full-size photo. The blend amount is upsampled guided by colour: of the 2x2 small pixels
        // around a full-size pixel, those whose colour matches it count most, so the outline follows the real edge.
        val row = IntArray(w)
        val fx = (sw - 1f) / max(1, w - 1)
        val fy = (sh - 1f) / max(1, h - 1)
        val amount = FloatArray(sw * sh) { i -> PortraitMask.smoothstep(0.5f, 2f, coc[i]) }
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            val syf = y * fy
            val y0 = syf.toInt().coerceIn(0, sh - 1)
            val y1 = min(sh - 1, y0 + 1)
            val ty = syf - y0
            for (x in 0 until w) {
                val sxf = x * fx
                val x0 = sxf.toInt().coerceIn(0, sw - 1)
                val x1 = min(sw - 1, x0 + 1)
                val tx = sxf - x0
                val c = row[x]
                val t = guidedAmount(amount, src, sw, c, x0, x1, y0, y1, tx, ty)
                if (t <= 0.001f) continue
                val br = lerpChannel(blurred, sw, x0, x1, y0, y1, tx, ty, 16)
                val bg = lerpChannel(blurred, sw, x0, x1, y0, y1, tx, ty, 8)
                val bb = lerpChannel(blurred, sw, x0, x1, y0, y1, tx, ty, 0)
                val nr = (((c shr 16) and 0xFF) * (1 - t) + br * t).toInt().coerceIn(0, 255)
                val ng = (((c shr 8) and 0xFF) * (1 - t) + bg * t).toInt().coerceIn(0, 255)
                val nb = ((c and 0xFF) * (1 - t) + bb * t).toInt().coerceIn(0, 255)
                row[x] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            }
            bitmap.setPixels(row, 0, w, 0, y, w, 1)
        }
        return true
    }

    /** Joint bilateral (5x5) on the mask, guided by the picture's colours: snaps the outline to real edges. */
    private fun refineMask(mask: FloatArray, img: IntArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        val spatial = FloatArray(25) { k -> val i = k % 5 - 2; val j = k / 5 - 2; kotlin.math.exp(-(i * i + j * j) * 0.25f) }
        for (y in 0 until h) for (x in 0 until w) {
            val c0 = img[y * w + x]
            var acc = 0f; var total = 0f
            for (k in 0 until 25) {
                val sx = (x + k % 5 - 2).coerceIn(0, w - 1)
                val sy = (y + k / 5 - 2).coerceIn(0, h - 1)
                val j = sy * w + sx
                val wt = spatial[k] * colourWeight(c0, img[j])
                acc += mask[j] * wt; total += wt
            }
            out[y * w + x] = acc / max(total, 1e-4f)
        }
        return out
    }

    /** exp(-|colour difference|² × 60) on 0..1 colours, like the GPU shader (fast approximation). */
    private fun colourWeight(a: Int, b: Int): Float {
        val dr = (((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) / 255f
        val dg = (((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) / 255f
        val db = ((a and 0xFF) - (b and 0xFF)) / 255f
        val e = (dr * dr + dg * dg + db * db) * 60f
        return 1f / (1f + e + 0.5f * e * e)
    }

    private fun guidedAmount(
        a: FloatArray, img: IntArray, w: Int, c: Int, x0: Int, x1: Int, y0: Int, y1: Int, tx: Float, ty: Float,
    ): Float {
        val w00 = (1 - tx) * (1 - ty) * colourWeight(c, img[y0 * w + x0])
        val w10 = tx * (1 - ty) * colourWeight(c, img[y0 * w + x1])
        val w01 = (1 - tx) * ty * colourWeight(c, img[y1 * w + x0])
        val w11 = tx * ty * colourWeight(c, img[y1 * w + x1])
        val total = w00 + w10 + w01 + w11
        if (total < 1e-5f) return lerp2(a, w, x0, x1, y0, y1, tx, ty)
        return (a[y0 * w + x0] * w00 + a[y0 * w + x1] * w10 + a[y1 * w + x0] * w01 + a[y1 * w + x1] * w11) / total
    }

    private fun lerp2(a: FloatArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int, tx: Float, ty: Float): Float {
        val top = a[y0 * w + x0] * (1 - tx) + a[y0 * w + x1] * tx
        val bottom = a[y1 * w + x0] * (1 - tx) + a[y1 * w + x1] * tx
        return top * (1 - ty) + bottom * ty
    }

    private fun lerpChannel(a: IntArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int, tx: Float, ty: Float, shift: Int): Float {
        fun ch(i: Int) = ((a[i] shr shift) and 0xFF).toFloat()
        val top = ch(y0 * w + x0) * (1 - tx) + ch(y0 * w + x1) * tx
        val bottom = ch(y1 * w + x0) * (1 - tx) + ch(y1 * w + x1) * tx
        return top * (1 - ty) + bottom * ty
    }
}
