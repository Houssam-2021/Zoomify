package com.zoomify.camera

import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import androidx.camera.core.ImageCapture
import androidx.camera.video.MediaStoreOutputOptions
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

object MediaStoreHelper {
    private const val FOLDER = "DCIM/MegaCam"

    fun imageOutputOptions(
        context: Context, name: String, mimeType: String, metadata: ImageCapture.Metadata,
    ): ImageCapture.OutputFileOptions {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
        }
        return ImageCapture.OutputFileOptions.Builder(
            context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
        ).setMetadata(metadata).build()
    }

    /**
     * MegaCam Lab: joins the segments of a recording that switched lens (one MP4 per lens, same codec settings)
     * into one video in the gallery, without re-encoding: samples are copied and their timestamps shifted so each
     * segment follows the previous one. Returns null if they can't be joined (e.g. different resolutions); the
     * caller then saves them separately. A single segment is simply copied.
     */
    fun saveJoinedVideo(context: Context, segments: List<File>, name: String): Uri? {
        val parts = segments.filter { it.length() > 0 }
        if (parts.isEmpty()) return null
        if (parts.size == 1) return copyVideoToGallery(context, parts[0], name)
        fun formats(f: File): Pair<MediaFormat?, MediaFormat?> {
            val ex = MediaExtractor()
            return try {
                ex.setDataSource(f.absolutePath)
                var video: MediaFormat? = null
                var audio: MediaFormat? = null
                for (i in 0 until ex.trackCount) {
                    val fmt = ex.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && video == null) video = fmt
                    if (mime.startsWith("audio/") && audio == null) audio = fmt
                }
                video to audio
            } catch (e: Exception) { null to null } finally { ex.release() }
        }
        val all = parts.map(::formats)
        val (firstVideo, firstAudio) = all[0]
        if (firstVideo == null) return null
        val sameShape = all.all { (v, a) ->
            v != null && v.getString(MediaFormat.KEY_MIME) == firstVideo.getString(MediaFormat.KEY_MIME) &&
                v.getInteger(MediaFormat.KEY_WIDTH) == firstVideo.getInteger(MediaFormat.KEY_WIDTH) &&
                v.getInteger(MediaFormat.KEY_HEIGHT) == firstVideo.getInteger(MediaFormat.KEY_HEIGHT) &&
                (a == null) == (firstAudio == null)
        }
        if (!sameShape) return null
        val rotation = runCatching {
            MediaMetadataRetriever().run {
                try { setDataSource(parts[0].absolutePath); extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0 }
                finally { release() }
            }
        }.getOrDefault(0)

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        var ok = false
        try {
            resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    muxer.setOrientationHint(rotation)
                    val videoOut = muxer.addTrack(firstVideo)
                    val audioOut = firstAudio?.let { muxer.addTrack(it) } ?: -1
                    muxer.start()
                    val buffer = ByteBuffer.allocate(8 * 1024 * 1024)
                    val info = MediaCodec.BufferInfo()
                    var offsetUs = 0L
                    for (part in parts) {
                        val ex = MediaExtractor()
                        try {
                            ex.setDataSource(part.absolutePath)
                            val map = HashMap<Int, Int>()
                            for (i in 0 until ex.trackCount) {
                                val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                                val out = when {
                                    mime.startsWith("video/") && videoOut >= 0 && map.values.none { it == videoOut } -> videoOut
                                    mime.startsWith("audio/") && audioOut >= 0 && map.values.none { it == audioOut } -> audioOut
                                    else -> continue
                                }
                                ex.selectTrack(i)
                                map[i] = out
                            }
                            var startUs = -1L
                            var lastUs = 0L
                            while (true) {
                                val size = ex.readSampleData(buffer, 0)
                                if (size < 0) break
                                val out = map[ex.sampleTrackIndex]
                                if (out != null) {
                                    if (startUs < 0) startUs = ex.sampleTime
                                    val pts = ex.sampleTime - startUs
                                    if (pts >= 0) {
                                        info.set(0, size, offsetUs + pts,
                                            if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                                        muxer.writeSampleData(out, buffer, info)
                                        if (pts > lastUs) lastUs = pts
                                    }
                                }
                                ex.advance()
                            }
                            offsetUs += lastUs + 33_333L   // the next segment starts one frame after this one ends
                        } finally { ex.release() }
                    }
                    muxer.stop()
                    ok = true
                } finally { runCatching { muxer.release() } }
            }
        } catch (e: Exception) {
            android.util.Log.w("Zoomify", "Joining recording segments failed", e)
        }
        return if (ok) {
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } else {
            resolver.delete(uri, null, null)
            null
        }
    }

    /** Copies a finished MP4 into DCIM/MegaCam. */
    fun copyVideoToGallery(context: Context, file: File, name: String): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    fun videoOutputOptions(context: Context, name: String): MediaStoreOutputOptions {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
        }
        return MediaStoreOutputOptions.Builder(context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values)
            .build()
    }

    /**
     * Velora's "Full-res colors", done properly: starts from the camera's full-resolution JPEG (not a video frame),
     * applies digital zoom (centre crop scaled back to full size), the colour look and the LUT, keeps EXIF, and
     * saves at JPEG quality 98. Returns the saved Uri and a size label.
     */
    fun saveProcessedJpeg(
        context: Context, source: File, zoom: Float, look: ColorLook, lut: Lut?, name: String,
    ): Pair<Uri, String>? {
        val options = BitmapFactory.Options().apply { inMutable = true }
        @Suppress("DEPRECATION")
        val decoder = BitmapRegionDecoder.newInstance(source.absolutePath, false) ?: return null
        val width = decoder.width
        val height = decoder.height
        val cropWidth = (width / zoom).toInt().coerceIn(1, width)
        val cropHeight = (height / zoom).toInt().coerceIn(1, height)
        val left = (width - cropWidth) / 2
        val top = (height - cropHeight) / 2
        val region = decoder.decodeRegion(Rect(left, top, left + cropWidth, top + cropHeight), options)
        decoder.recycle()
        var bitmap = region
        if (cropWidth != width || cropHeight != height) {
            bitmap = Bitmap.createScaledBitmap(region, width, height, true)
            if (bitmap !== region) region.recycle()
        }
        if (!bitmap.isMutable) {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            bitmap.recycle()
            bitmap = copy
        }
        ColorLookProcessor.apply(bitmap, look, lut)

        val temp = File(context.cacheDir, "$name-processed.jpg")
        FileOutputStream(temp).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 98, it) }
        bitmap.recycle()
        copyExif(source, temp)

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { out -> temp.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        temp.delete()
        return uri to "full res $width×$height"
    }

    private fun copyExif(from: File, to: File) {
        try {
            val source = ExifInterface(from.absolutePath)
            val target = ExifInterface(to.absolutePath)
            val tags = listOf(
                ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
                ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
                ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH,
            )
            for (tag in tags) source.getAttribute(tag)?.let { target.setAttribute(tag, it) }
            target.saveAttributes()
        } catch (e: Exception) {
            // EXIF is nice to have; the photo itself is already saved.
        }
    }

    /**
     * The real frame rate of a saved video: video samples counted from the file itself, over the video track's
     * duration (not the container's nominal rate). Returns (fps, frames), or null if the file can't be read.
     */
    fun recordedFrameRate(context: Context, uri: Uri): Pair<Double, Int>? = try {
        val extractor = android.media.MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return null
            extractor.selectTrack(track)
            var frames = 0
            var first = -1L
            var last = -1L
            var previous = Long.MIN_VALUE
            var repeated = 0
            while (true) {
                val t = extractor.sampleTime
                if (t < 0) break
                if (first < 0 || t < first) first = t
                if (t == previous) repeated++
                previous = t
                last = maxOf(last, t)
                frames++
                if (!extractor.advance()) break
            }
            if (frames < 2 || last <= first) null
            else Pair((frames - 1 - repeated) * 1_000_000.0 / (last - first), frames)
        } finally {
            extractor.release()
        }
    } catch (e: Exception) {
        null
    }

    fun loadThumbnail(context: Context, uri: Uri, size: Int = 240): Bitmap? = try {
        context.contentResolver.loadThumbnail(uri, Size(size, size), null)
    } catch (e: Exception) {
        null
    }
}
