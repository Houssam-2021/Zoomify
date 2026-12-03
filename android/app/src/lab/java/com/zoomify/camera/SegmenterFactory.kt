package com.zoomify.camera

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/** MegaCam Lab: ML Kit selfie segmentation (on-device, bundled model) finds people for Portrait. */
object SegmenterFactory {
    fun create(stream: Boolean): PortraitSegmenter? = try { MlKitSegmenter(stream) } catch (e: Throwable) { null }
}

private class MlKitSegmenter(stream: Boolean) : PortraitSegmenter {
    private val client: Segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(if (stream) SelfieSegmenterOptions.STREAM_MODE else SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
    )

    override fun segment(upright: Bitmap): SegmentMask? {
        val mask = Tasks.await(client.process(InputImage.fromBitmap(upright, 0)), 3, TimeUnit.SECONDS)
        val buffer = mask.buffer
        buffer.rewind()
        val values = FloatArray(mask.width * mask.height)
        buffer.order(ByteOrder.nativeOrder()).asFloatBuffer().get(values)
        return SegmentMask(mask.width, mask.height, values)
    }

    override fun close() = client.close()
}
