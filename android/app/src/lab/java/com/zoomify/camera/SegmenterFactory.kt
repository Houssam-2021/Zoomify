package com.zoomify.camera

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MegaCam Lab: Portrait's subject finder. Two on-device ML Kit models, combined (the larger value wins):
 *  - selfie segmentation: people, fast (every other preview frame), sharp around hair;
 *  - subject segmentation: any main subject (pets, objects, plants). Slower, so in the live preview it runs on
 *    its own thread as often as it can and its latest mask is reused in between.
 */
object SegmenterFactory {
    fun create(context: Context, stream: Boolean): PortraitSegmenter? =
        try { CombinedSegmenter(context.applicationContext, stream) } catch (e: Throwable) { null }
}

private class CombinedSegmenter(context: Context, private val stream: Boolean) : PortraitSegmenter {
    private val people: Segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(if (stream) SelfieSegmenterOptions.STREAM_MODE else SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
    )
    private val subjects: SubjectSegmenter = SubjectSegmentation.getClient(
        SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build()
    )
    private val subjectThread = Executors.newSingleThreadExecutor()
    private val subjectBusy = AtomicBoolean(false)
    @Volatile private var lastSubject: SegmentMask? = null

    init {
        // The subject model isn't inside the APK: ask Play services to fetch it now (no-op once it's there).
        runCatching {
            ModuleInstall.getClient(context)
                .installModules(ModuleInstallRequest.newBuilder().addApi(subjects).build())
        }
    }

    override fun segment(upright: Bitmap): SegmentMask? {
        val person = runCatching { segmentPeople(upright) }.getOrNull()
        val subject = if (stream) {
            // Live: start a subject pass on a copy if none is running; use the latest finished one.
            if (subjectBusy.compareAndSet(false, true)) {
                val copy = upright.copy(Bitmap.Config.ARGB_8888, false)
                subjectThread.execute {
                    try { lastSubject = segmentSubject(copy) } catch (e: Throwable) { /* model not downloaded yet */ }
                    finally { subjectBusy.set(false) }
                }
            }
            lastSubject?.takeIf { it.width == upright.width && it.height == upright.height }
        } else {
            try { segmentSubject(upright) } catch (e: Throwable) { Log.w("Zoomify", "Subject segmentation unavailable", e); null }
        }
        return combine(person, subject)
    }

    private fun segmentPeople(bitmap: Bitmap): SegmentMask {
        val mask = Tasks.await(people.process(InputImage.fromBitmap(bitmap, 0)), 3, TimeUnit.SECONDS)
        val buffer = mask.buffer
        buffer.rewind()
        val values = FloatArray(mask.width * mask.height)
        buffer.order(ByteOrder.nativeOrder()).asFloatBuffer().get(values)
        return SegmentMask(mask.width, mask.height, values)
    }

    private fun segmentSubject(bitmap: Bitmap): SegmentMask? {
        val result = Tasks.await(subjects.process(InputImage.fromBitmap(bitmap, 0)), 5, TimeUnit.SECONDS)
        val buffer = result.foregroundConfidenceMask ?: return null
        buffer.rewind()
        val values = FloatArray(bitmap.width * bitmap.height)
        if (buffer.remaining() < values.size) return null
        buffer.get(values)
        return SegmentMask(bitmap.width, bitmap.height, values)
    }

    private fun combine(a: SegmentMask?, b: SegmentMask?): SegmentMask? {
        if (a == null) return b
        if (b == null || b.width != a.width || b.height != a.height) return a
        return SegmentMask(a.width, a.height, FloatArray(a.values.size) { i -> maxOf(a.values[i], b.values[i]) })
    }

    override fun close() {
        people.close()
        subjects.close()
        subjectThread.shutdown()
    }
}
