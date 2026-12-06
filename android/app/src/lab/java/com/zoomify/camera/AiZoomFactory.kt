package com.zoomify.camera

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** MegaCam Lab: AI Zoom Enhance engine (see [AiZoom] for what it does and how it stays safe). */
object AiZoomFactory {
    fun create(context: Context): AiZoomEngine? =
        try { LabAiZoom(context.applicationContext) } catch (e: Throwable) { Log.w(TAG, "AI Zoom unavailable", e); null }
}

private const val TAG = "MegaCamAI"

/** The only server models are downloaded from (Qualcomm AI Hub's public model assets). */
private const val HOST = "qaihub-public-assets.s3.us-west-2.amazonaws.com"
private const val BASE = "https://$HOST/qai-hub-models/models"

/**
 * A pinned model. Both fingerprints were taken from the official v0.68.0 release and checked by running each model
 * (128×128 RGB in, 512×512 out) before being written here; any other file is refused.
 */
private class Entry(
    val id: String, val title: String, val about: String,
    val path: String, val zipBytes: Long, val zipSha: String,
    val fileName: String, val fileBytes: Long, val fileSha: String,
    val minRamGb: Float, val creative: Boolean, val slow: Boolean, val license: String,
    /** Most 128-px tiles one photo may use; bigger crops are reduced first so the phone isn't busy for minutes. */
    val tileBudget: Int,
)

private val CATALOG = listOf(
    Entry("xlsr", "Lite · XLSR",
        "Tiny and fast; for any phone. Gentle sharpening, very faithful.",
        "xlsr/releases/v0.68.0/xlsr-tflite-w8a8.zip", 32614,
        "eac45694ec85e4082355e7ea322fde142680c2354a504d6a3e91c67170357f78",
        "xlsr-tflite-w8a8/xlsr.tflite", 47608,
        "f48a6d0792cfd4f283db31853fa2c820517bd236c0efce6762bc661c8183c9ea",
        0f, creative = false, slow = false, license = "BSD-3-Clause", tileBudget = 500),
    Entry("quicksrnet_small", "Fast · QuickSRNet Small",
        "Small and quick, a little crisper than Lite. Very faithful.",
        "quicksrnetsmall/releases/v0.68.0/quicksrnetsmall-tflite-float.zip", 127532,
        "61c5fd1df4dbf6474e31632133b78b463d8db0d277d8462355a4af710f315e1a",
        "quicksrnetsmall-tflite-float/quicksrnetsmall.tflite", 136904,
        "99efece13208a4af3b51e871adec040271c78f802e4f572f5afb94cc7dfb460c",
        2.5f, creative = false, slow = false, license = "BSD-3-Clause", tileBudget = 500),
    Entry("sesr_m5", "Balanced · SESR-M5",
        "The most faithful of all in our tests: cleans edges without adding anything.",
        "sesr_m5/releases/v0.68.0/sesr_m5-tflite-float.zip", 1299651,
        "9fbb96767d75e47f365a72e4933a6924d1bde423e47a8b1e1096c080c4a2f25a",
        "sesr_m5-tflite-float/sesr_m5.tflite", 1381076,
        "d03b68aab59dbe81a7a95e1f5c1ebcc9309e5f7350efb124367e255bd4c5d15e",
        3.3f, creative = false, slow = false, license = "BSD-3-Clause", tileBudget = 300),
    Entry("quicksrnet_large", "Detail · QuickSRNet Large",
        "More detail on text, edges and fur while staying faithful. Mid-range and flagship phones.",
        "quicksrnetlarge/releases/v0.68.0/quicksrnetlarge-tflite-float.zip", 1636186,
        "dde96659e411045f518b4c52cd94840595944d89b7013f999cc99b1c2416d863",
        "quicksrnetlarge-tflite-float/quicksrnetlarge.tflite", 1752692,
        "8f13d1a13ef6f26c8f76d62f59fad181a443611f05f5f9e966244af50ba5453a",
        5f, creative = false, slow = false, license = "BSD-3-Clause", tileBudget = 250),
    Entry("real_esrgan_general", "Creative · Real-ESRGAN v3",
        "Crisper textures, but it adds detail that may not be there, so the pixel check keeps less of it.",
        "real_esrgan_general_x4v3/releases/v0.68.0/real_esrgan_general_x4v3-tflite-float.zip", 4539146,
        "9201a46c2ed579d81890d54af166dda55bb0fd52082419ea7e4fa43e24032ace",
        "real_esrgan_general_x4v3-tflite-float/real_esrgan_general_x4v3.tflite", 4878692,
        "fab7dbebfe253971b8b08c481d56c0bd0d10c89adf1e7b824183b62c9638fbc7",
        5f, creative = true, slow = true, license = "BSD-3-Clause", tileBudget = 60),
    Entry("esrgan", "Max · ESRGAN",
        "Best detail in our tests, but big (62 MB) and slow: up to a minute per photo. Flagships only.",
        "esrgan/releases/v0.68.0/esrgan-tflite-float.zip", 62007070,
        "014e5e20b22101317af104a405fec360e2dffa1222c181adb48ce7de5be1052c",
        "esrgan-tflite-float/esrgan.tflite", 67024584,
        "6a6654727ec5fbeb3a2396b116777c1c069832d39372004e05dd250059521a45",
        7f, creative = false, slow = true, license = "Apache-2.0", tileBudget = 20),
)

private const val TILE = 128
private const val SCALE = 4
private const val PAD = 8                    // input pixels of context around each tile, cut off afterwards
private const val STRIDE = TILE - 2 * PAD
private const val BLOCK = 8                  // pixel check granularity (input pixels)

private class LabAiZoom(private val context: Context) : AiZoomEngine {
    private val dir = File(context.filesDir, "ai_models").apply { mkdirs() }

    /** Memory the phone reports, in GiB (a "4 GB" phone reports about 3.6). */
    private val ramGb: Float = runCatching {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        info.totalMem / (1024f * 1024f * 1024f)
    }.getOrDefault(2f)

    override val models: List<AiModel> = CATALOG.map { e ->
        AiModel(
            id = e.id, title = e.title, about = e.about, downloadBytes = e.zipBytes, creative = e.creative,
            unavailableReason = if (ramGb + 0.4f < e.minRamGb) "Needs a phone with more memory" else null,
            slow = e.slow, license = e.license,
        )
    }

    override val recommendedId: String = when {
        ramGb < 2.5f || Build.VERSION.SDK_INT < 26 && ramGb < 3.3f -> "xlsr"
        ramGb < 5f -> "sesr_m5"
        else -> "quicksrnet_large"
    }

    private fun entry(id: String) = CATALOG.firstOrNull { it.id == id }
    private fun modelFile(e: Entry) = File(dir, "${e.id}.tflite")

    override fun isInstalled(id: String): Boolean {
        val e = entry(id) ?: return false
        val f = modelFile(e)
        return f.isFile && f.length() == e.fileBytes
    }

    override fun delete(id: String) {
        entry(id)?.let { modelFile(it).delete() }
    }

    override fun download(id: String, onProgress: (Float) -> Unit): String? {
        val e = entry(id) ?: return "Unknown model"
        if (models.first { it.id == id }.unavailableReason != null) return "Not available on this phone"
        val url = URL("$BASE/${e.path}")
        if (url.protocol != "https" || url.host != HOST) return "Blocked: not the trusted model server"
        val zip = File(dir, "${e.id}.zip.part")
        val part = File(dir, "${e.id}.tflite.part")
        try {
            val conn = url.openConnection() as HttpsURLConnection
            conn.instanceFollowRedirects = false          // never follow the download to another server
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "MegaCam-Lab")
            try {
                if (conn.responseCode != 200) return "Download failed (HTTP ${conn.responseCode})"
                val length = conn.contentLengthLong
                if (length != -1L && length != e.zipBytes) return "Unexpected file size: not installed"
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(zip).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > e.zipBytes) return "File too large: not installed"
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                            onProgress(total.toFloat() / e.zipBytes)
                        }
                    }
                }
                if (total != e.zipBytes || hex(digest.digest()) != e.zipSha) {
                    return "Fingerprint mismatch: the file isn't the verified model, not installed"
                }
            } finally {
                conn.disconnect()
            }
            // Take only the one expected file out of the archive, into a fixed name (no paths from the archive used).
            var found = false
            ZipInputStream(FileInputStream(zip)).use { archive ->
                while (true) {
                    val item = archive.nextEntry ?: break
                    if (item.isDirectory || item.name != e.fileName) continue
                    var total = 0L
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = archive.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > e.fileBytes) return "Model file too large: not installed"
                            out.write(buf, 0, n)
                        }
                    }
                    found = true
                    break
                }
            }
            if (!found) return "Model file missing from the download: not installed"
            if (part.length() != e.fileBytes || sha256(part) != e.fileSha) {
                return "Model fingerprint mismatch: not installed"
            }
            val target = modelFile(e)
            target.delete()
            if (!part.renameTo(target)) return "Could not save the model"
            return null
        } catch (ex: Exception) {
            Log.w(TAG, "Model download failed", ex)
            return "Download failed: ${ex.javaClass.simpleName}${ex.message?.let { " ($it)" } ?: ""}"
        } finally {
            zip.delete()
            part.delete()
        }
    }

    override fun enhance(input: Bitmap, id: String, maxWidth: Int, maxHeight: Int): AiEnhanceResult {
        val e = entry(id) ?: return AiEnhanceResult(null, "AI: unknown model")
        val file = modelFile(e)
        // Checked again before every use, so a changed or damaged file is never run.
        if (!file.isFile || sha256(file) != e.fileSha) {
            file.delete()
            return AiEnhanceResult(null, "AI: model missing or changed, download it again")
        }
        val shortTitle = e.title.substringAfter("· ")
        val labelsBefore = labels(input)

        // Keep the work within the model's budget: a large crop is reduced first.
        var src = input
        val tiles = ceil(input.width / STRIDE.toFloat()) * ceil(input.height / STRIDE.toFloat())
        if (tiles > e.tileBudget) {
            val f = sqrt(e.tileBudget / tiles)
            src = Bitmap.createScaledBitmap(input, max(1, (input.width * f).toInt()), max(1, (input.height * f).toInt()), true)
        }
        val w = src.width
        val h = src.height
        // Final size: 4× the crop, but never bigger than the sensor's full photo.
        val fit = min(1f, min(maxWidth / (SCALE * w).toFloat(), maxHeight / (SCALE * h).toFloat()))
        val outW = max(1, (SCALE * w * fit).roundToInt())
        val outH = max(1, (SCALE * h * fit).roundToInt())
        val ratio = outW / (SCALE * w).toFloat()

        val pixels = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
        if (src !== input) src.recycle()
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        val options = Interpreter.Options().setNumThreads(min(4, Runtime.getRuntime().availableProcessors()))
        var keptSum = 0.0
        var keptCount = 0
        try {
            Interpreter(file, options).use { model ->
                val inT = model.getInputTensor(0)
                val outT = model.getOutputTensor(0)
                val inShape = inT.shape()
                val outShape = outT.shape()
                if (!inShape.contentEquals(intArrayOf(1, TILE, TILE, 3)) ||
                    !outShape.contentEquals(intArrayOf(1, TILE * SCALE, TILE * SCALE, 3))
                ) return AiEnhanceResult(null, "AI: unexpected model shape")
                val inFloat = inT.dataType() == DataType.FLOAT32
                val outFloat = outT.dataType() == DataType.FLOAT32
                val inSigned = inT.dataType() == DataType.INT8
                val outSigned = outT.dataType() == DataType.INT8
                val inQ = inT.quantizationParams()
                val outQ = outT.quantizationParams()
                val inBuf = ByteBuffer.allocateDirect(TILE * TILE * 3 * (if (inFloat) 4 else 1)).order(ByteOrder.nativeOrder())
                val outSize = TILE * SCALE * TILE * SCALE * 3
                val outBuf = ByteBuffer.allocateDirect(outSize * (if (outFloat) 4 else 1)).order(ByteOrder.nativeOrder())

                val tileIn = IntArray(TILE * TILE)
                val sr = IntArray(TILE * SCALE * TILE * SCALE)
                val coreMax = STRIDE * SCALE
                val core = IntArray(coreMax * coreMax)
                val coreBitmap = Bitmap.createBitmap(coreMax, coreMax, Bitmap.Config.ARGB_8888)
                val guardMin = if (e.creative) 2.5f else 4f
                val guardMax = if (e.creative) 6f else 10f

                var y0 = 0
                while (y0 < h) {
                    val y1 = min(y0 + STRIDE, h)
                    var x0 = 0
                    while (x0 < w) {
                        val x1 = min(x0 + STRIDE, w)
                        val ox = x0 - PAD
                        val oy = y0 - PAD
                        // Tile with clamped edges.
                        for (j in 0 until TILE) {
                            val sy = (oy + j).coerceIn(0, h - 1)
                            for (i in 0 until TILE) tileIn[j * TILE + i] = pixels[sy * w + (ox + i).coerceIn(0, w - 1)]
                        }
                        inBuf.rewind()
                        for (p in tileIn) {
                            for (shift in intArrayOf(16, 8, 0)) {
                                val v = (p shr shift) and 0xff
                                if (inFloat) inBuf.putFloat(v / 255f)
                                else {
                                    val q = (v / 255f / inQ.scale + inQ.zeroPoint).roundToInt()
                                    inBuf.put((if (inSigned) q.coerceIn(-128, 127) else q.coerceIn(0, 255)).toByte())
                                }
                            }
                        }
                        inBuf.rewind()
                        outBuf.rewind()
                        model.run(inBuf, outBuf)
                        outBuf.rewind()
                        for (k in 0 until TILE * SCALE * TILE * SCALE) {
                            var rgb = 0
                            for (c in 0 until 3) {
                                val v = if (outFloat) outBuf.getFloat() * 255f else {
                                    val raw = outBuf.get().toInt()
                                    val q = if (outSigned) raw else raw and 0xff
                                    (q - outQ.zeroPoint) * outQ.scale * 255f
                                }
                                rgb = (rgb shl 8) or v.roundToInt().coerceIn(0, 255)
                            }
                            sr[k] = rgb
                        }
                        val kept = guard(tileIn, sr, x1 - x0, y1 - y0, guardMin, guardMax)
                        keptSum += kept
                        keptCount++

                        // Copy the tile's core (without its context border) and draw it at the final scale.
                        val cw = (x1 - x0) * SCALE
                        val ch = (y1 - y0) * SCALE
                        val off = PAD * SCALE
                        for (j in 0 until ch) {
                            val srcRow = (off + j) * TILE * SCALE + off
                            for (i in 0 until cw) core[j * coreMax + i] = sr[srcRow + i] or (0xff shl 24)
                        }
                        coreBitmap.setPixels(core, 0, coreMax, 0, 0, cw, ch)
                        val dst = RectF(x0 * SCALE * ratio, y0 * SCALE * ratio, x1 * SCALE * ratio, y1 * SCALE * ratio)
                        canvas.drawBitmap(coreBitmap, Rect(0, 0, cw, ch), dst, paint)
                        x0 = x1
                    }
                    y0 = y1
                }
                coreBitmap.recycle()
            }
        } catch (t: Throwable) {
            out.recycle()
            Log.w(TAG, "Enhance failed", t)
            return AiEnhanceResult(null, "AI: could not run $shortTitle on this phone")
        }

        // Subject check: the enhanced photo must still show what the original showed.
        val labelsAfter = run {
            val small = Bitmap.createScaledBitmap(out, input.width, input.height, true)
            labels(small).also { if (small !== out) small.recycle() }
        }
        val main = labelsBefore.firstOrNull { it.second >= 0.6f }
        if (main != null && labelsAfter.none { it.first == main.first && it.second >= 0.35f }) {
            out.recycle()
            return AiEnhanceResult(null,
                "AI result didn't look like the original (${main.first}): not saved, original kept")
        }
        val keptPct = if (keptCount == 0) 0 else (100 * keptSum / keptCount).roundToInt()
        val seen = labelsBefore.take(3).joinToString(", ") { it.first }.ifEmpty { "nothing specific" }
        return AiEnhanceResult(out, "AI enhanced copy saved · $shortTitle · sees: $seen · AI detail kept $keptPct%")
    }

    /**
     * Pixel check, in place on [sr]. For each 8×8 block of the tile's core, the AI result is shrunk back (4×4
     * average) and compared with the original. Small differences are what sharpening looks like; large ones mean
     * the model drew something that isn't there, so that area falls back towards a plain upscale. Returns the
     * share of AI detail kept (0..1).
     */
    private fun guard(tileIn: IntArray, sr: IntArray, coreW: Int, coreH: Int, minDiff: Float, maxDiff: Float): Double {
        val bx = ceil(coreW / BLOCK.toFloat()).toInt()
        val by = ceil(coreH / BLOCK.toFloat()).toInt()
        val alpha = FloatArray(bx * by)
        val big = TILE * SCALE
        for (b in 0 until by) for (a in 0 until bx) {
            var diff = 0f
            var n = 0
            val ys = PAD + b * BLOCK
            val xs = PAD + a * BLOCK
            for (y in ys until min(ys + BLOCK, PAD + coreH)) for (x in xs until min(xs + BLOCK, PAD + coreW)) {
                var r = 0; var g = 0; var bl = 0
                for (dy in 0 until SCALE) for (dx in 0 until SCALE) {
                    val p = sr[(y * SCALE + dy) * big + x * SCALE + dx]
                    r += (p shr 16) and 0xff; g += (p shr 8) and 0xff; bl += p and 0xff
                }
                val o = tileIn[y * TILE + x]
                diff += (abs(r / 16f - ((o shr 16) and 0xff)) + abs(g / 16f - ((o shr 8) and 0xff)) +
                    abs(bl / 16f - (o and 0xff))) / 3f
                n++
            }
            val d = if (n == 0) 0f else diff / n
            alpha[b * bx + a] = ((maxDiff - d) / (maxDiff - minDiff)).coerceIn(0f, 1f)
        }
        if (alpha.all { it >= 0.999f }) return 1.0
        // Blend each output pixel between the AI result and a plain bilinear upscale, with the block weights
        // interpolated smoothly so no block edges show.
        for (oy in PAD * SCALE until (PAD + coreH) * SCALE) {
            val iy = (oy + 0.5f) / SCALE - 0.5f
            val by0 = ((iy - PAD) / BLOCK - 0.5f)
            for (ox in PAD * SCALE until (PAD + coreW) * SCALE) {
                val ix = (ox + 0.5f) / SCALE - 0.5f
                val bx0 = ((ix - PAD) / BLOCK - 0.5f)
                val k = bilinearAlpha(alpha, bx, by, bx0, by0)
                if (k >= 0.999f) continue
                val plain = bilinearPixel(tileIn, ix, iy)
                val i = oy * big + ox
                sr[i] = mix(plain, sr[i], k)
            }
        }
        return alpha.average()
    }

    private fun bilinearAlpha(a: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = cx.toInt(); val y0 = cy.toInt()
        val x1 = min(x0 + 1, w - 1); val y1 = min(y0 + 1, h - 1)
        val fx = cx - x0; val fy = cy - y0
        val top = a[y0 * w + x0] * (1 - fx) + a[y0 * w + x1] * fx
        val bottom = a[y1 * w + x0] * (1 - fx) + a[y1 * w + x1] * fx
        return top * (1 - fy) + bottom * fy
    }

    private fun bilinearPixel(t: IntArray, x: Float, y: Float): Int {
        val cx = x.coerceIn(0f, TILE - 1f)
        val cy = y.coerceIn(0f, TILE - 1f)
        val x0 = cx.toInt(); val y0 = cy.toInt()
        val x1 = min(x0 + 1, TILE - 1); val y1 = min(y0 + 1, TILE - 1)
        val fx = cx - x0; val fy = cy - y0
        var rgb = 0
        for (shift in intArrayOf(16, 8, 0)) {
            fun c(p: Int) = ((p shr shift) and 0xff).toFloat()
            val top = c(t[y0 * TILE + x0]) * (1 - fx) + c(t[y0 * TILE + x1]) * fx
            val bottom = c(t[y1 * TILE + x0]) * (1 - fx) + c(t[y1 * TILE + x1]) * fx
            rgb = (rgb shl 8) or (top * (1 - fy) + bottom * fy).roundToInt().coerceIn(0, 255)
        }
        return rgb
    }

    private fun mix(a: Int, b: Int, k: Float): Int {
        var rgb = 0
        for (shift in intArrayOf(16, 8, 0)) {
            val va = (a shr shift) and 0xff
            val vb = (b shr shift) and 0xff
            rgb = (rgb shl 8) or (va + (vb - va) * k).roundToInt().coerceIn(0, 255)
        }
        return rgb
    }

    /** What's in the picture, on the phone (ML Kit's bundled labeler): label → confidence, best first. */
    private fun labels(bitmap: Bitmap): List<Pair<String, Float>> = try {
        val labeler = ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.3f).build())
        try {
            Tasks.await(labeler.process(InputImage.fromBitmap(bitmap, 0)), 20, TimeUnit.SECONDS)
                .sortedByDescending { it.confidence }
                .map { it.text to it.confidence }
        } finally {
            labeler.close()
        }
    } catch (t: Throwable) {
        Log.w(TAG, "Labeling failed", t)
        emptyList()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
