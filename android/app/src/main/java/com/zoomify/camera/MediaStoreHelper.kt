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
import android.os.Build
import android.os.Environment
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

    /**
     * Where a new gallery item goes. Android 10+: RELATIVE_PATH (+ IS_PENDING while it is written).
     * Android 7–9 (MegaCam Lab only): those columns don't exist, so the file's full path goes in DATA.
     */
    internal fun ContentValues.putLocation(folder: String, name: String, mimeType: String, pending: Boolean) {
        if (Build.VERSION.SDK_INT >= 29) {
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            if (pending) put(MediaStore.MediaColumns.IS_PENDING, 1)
        } else {
            val ext = when (mimeType) {
                "video/mp4" -> ".mp4"
                "image/jpeg" -> ".jpg"
                "image/x-adobe-dng" -> ".dng"
                else -> ""
            }
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStorageDirectory(), folder).apply { mkdirs() }
            val fileName = if (ext.isNotEmpty() && !name.endsWith(ext, ignoreCase = true)) name + ext else name
            @Suppress("DEPRECATION")
            put(MediaStore.MediaColumns.DATA, File(dir, fileName).absolutePath)
        }
    }

    /**
     * Makes a finished item visible: clears IS_PENDING on Android 10+; before that (MegaCam Lab on Android 7–9)
     * asks the media scanner to re-read the file so the gallery gets its real size and duration.
     */
    internal fun publish(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= 29) {
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } else {
            dataPath(context, uri)?.let { android.media.MediaScannerConnection.scanFile(context, arrayOf(it), null, null) }
        }
    }

    /** The file path of a gallery item (Android 7–9 only; Android 10+ doesn't give real paths). */
    @Suppress("DEPRECATION")
    private fun dataPath(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    /** A muxer writing to a gallery item: by file descriptor on Android 8+, by file path on Android 7. */
    private fun newMuxer(context: Context, uri: Uri, pfd: android.os.ParcelFileDescriptor): MediaMuxer =
        if (Build.VERSION.SDK_INT >= 26) {
            MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            MediaMuxer(dataPath(context, uri) ?: throw java.io.IOException("No file path for $uri"),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }

    fun imageOutputOptions(
        context: Context, name: String, mimeType: String, metadata: ImageCapture.Metadata,
    ): ImageCapture.OutputFileOptions {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            putLocation(FOLDER, name, mimeType, pending = false)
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
            putLocation(FOLDER, name, "video/mp4", pending = true)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        var ok = false
        try {
            resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val muxer = newMuxer(context, uri, pfd)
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
            publish(context, uri)
            uri
        } else {
            resolver.delete(uri, null, null)
            null
        }
    }

    /**
     * MegaCam Lab, uncut sound: joins video-only segments with one continuous audio recording. Each segment is
     * placed at the real time it started ([segments] holds each file with its start on the System.nanoTime clock,
     * like [audioStartNanos]), so picture and sound stay in sync: the gap during a lens switch shows as the
     * previous frame held while the sound continues. Returns null if it can't be done (the caller falls back).
     */
    fun saveRealTimeVideo(
        context: Context, segments: List<Pair<File, Long>>, audio: File, audioStartNanos: Long, name: String,
    ): Uri? {
        val parts = segments.filter { it.first.length() > 0 }
        // Every segment needs a known start time, or it couldn't be placed on the timeline.
        if (parts.isEmpty() || parts.any { it.second <= 0L } || audio.length() == 0L || audioStartNanos <= 0L) return null
        fun trackFormat(f: File, prefix: String): MediaFormat? {
            val ex = MediaExtractor()
            return try {
                ex.setDataSource(f.absolutePath)
                (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                    .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true }
            } catch (e: Exception) { null } finally { ex.release() }
        }
        val firstVideo = trackFormat(parts[0].first, "video/") ?: return null
        val audioFormat = trackFormat(audio, "audio/") ?: return null
        val sameShape = parts.all { (f, _) ->
            val v = trackFormat(f, "video/")
            v != null && v.getString(MediaFormat.KEY_MIME) == firstVideo.getString(MediaFormat.KEY_MIME) &&
                v.getInteger(MediaFormat.KEY_WIDTH) == firstVideo.getInteger(MediaFormat.KEY_WIDTH) &&
                v.getInteger(MediaFormat.KEY_HEIGHT) == firstVideo.getInteger(MediaFormat.KEY_HEIGHT)
        }
        if (!sameShape) return null
        val rotation = runCatching {
            MediaMetadataRetriever().run {
                try { setDataSource(parts[0].first.absolutePath); extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0 }
                finally { release() }
            }
        }.getOrDefault(0)
        // Common timeline: zero at the earliest start (audio or first video segment).
        val zero = minOf(audioStartNanos, parts.minOf { it.second })

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            putLocation(FOLDER, name, "video/mp4", pending = true)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        var ok = false
        try {
            resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val muxer = newMuxer(context, uri, pfd)
                try {
                    muxer.setOrientationHint(rotation)
                    val videoOut = muxer.addTrack(firstVideo)
                    val audioOut = muxer.addTrack(audioFormat)
                    muxer.start()
                    // Samples are written interleaved by time (video and audio alternating), so the muxer never
                    // has to hold a whole track in memory.
                    class Source(val files: List<Pair<File, Long>>, val prefix: String, val out: Int, capacity: Int) {
                        val buffer: ByteBuffer = ByteBuffer.allocate(capacity)
                        val info = MediaCodec.BufferInfo()
                        var has = false
                        private var index = -1
                        private var ex: MediaExtractor? = null
                        private var offsetUs = 0L
                        private var firstUs = -1L
                        private var lastPts = -1L

                        private fun open(): Boolean {
                            ex?.release(); ex = null
                            while (++index < files.size) {
                                val e = MediaExtractor()
                                try {
                                    e.setDataSource(files[index].first.absolutePath)
                                    val track = (0 until e.trackCount).firstOrNull {
                                        e.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
                                    }
                                    if (track != null) {
                                        e.selectTrack(track)
                                        ex = e
                                        offsetUs = (files[index].second - zero) / 1000
                                        firstUs = -1L
                                        return true
                                    }
                                } catch (x: Exception) { /* unreadable segment: skip it */ }
                                e.release()
                            }
                            return false
                        }

                        /** Loads the next sample (strictly increasing timestamps) into buffer/info. */
                        fun next() {
                            has = false
                            while (true) {
                                val e = ex ?: if (open()) ex!! else return
                                val size = e.readSampleData(buffer, 0)
                                if (size < 0) { if (!open()) return; continue }
                                if (firstUs < 0) firstUs = e.sampleTime
                                val pts = offsetUs + (e.sampleTime - firstUs)
                                val flags = if (e.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                e.advance()
                                if (pts > lastPts) {
                                    info.set(0, size, pts, flags)
                                    lastPts = pts
                                    has = true
                                    return
                                }
                            }
                        }

                        fun close() { ex?.release(); ex = null }
                    }
                    val video = Source(parts, "video/", videoOut, 8 * 1024 * 1024)
                    val sound = Source(listOf(audio to audioStartNanos), "audio/", audioOut, 512 * 1024)
                    try {
                        video.next(); sound.next()
                        while (video.has || sound.has) {
                            val src = when {
                                !sound.has -> video
                                !video.has -> sound
                                video.info.presentationTimeUs <= sound.info.presentationTimeUs -> video
                                else -> sound
                            }
                            muxer.writeSampleData(src.out, src.buffer, src.info)
                            src.next()
                        }
                    } finally { video.close(); sound.close() }
                    muxer.stop()
                    ok = true
                } finally { runCatching { muxer.release() } }
            }
        } catch (e: Exception) {
            android.util.Log.w("Zoomify", "Joining segments with continuous audio failed", e)
        }
        return if (ok) {
            publish(context, uri)
            uri
        } else {
            resolver.delete(uri, null, null)
            null
        }
    }

    /**
     * MegaCam Lab, Live Photo: copies [startUs]..[endUs] (relative to the file's first sample) of [src] into
     * [dst] without re-encoding. The clip starts at the video keyframe at or before [startUs]. Returns the clip's
     * start in the source's timeline, or null on failure.
     */
    fun trimClip(src: File, dst: File, startUs: Long, endUs: Long): Long? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(src.absolutePath)
            var videoIn = -1; var audioIn = -1
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoIn < 0) videoIn = i
                if (mime.startsWith("audio/") && audioIn < 0) audioIn = i
            }
            if (videoIn < 0) return null
            val rotation = runCatching {
                MediaMetadataRetriever().run {
                    try { setDataSource(src.absolutePath); extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0 }
                    finally { release() }
                }
            }.getOrDefault(0)
            // The file's own zero: its first video sample.
            ex.selectTrack(videoIn)
            val base = ex.sampleTime.coerceAtLeast(0)
            ex.seekTo(base + maxOf(0L, startUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val clipStart = ex.sampleTime.coerceAtLeast(base)
            ex.unselectTrack(videoIn)

            val muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation)
            val videoOut = muxer.addTrack(ex.getTrackFormat(videoIn))
            val audioOut = if (audioIn >= 0) muxer.addTrack(ex.getTrackFormat(audioIn)) else -1
            muxer.start()
            ex.selectTrack(videoIn)
            if (audioIn >= 0) ex.selectTrack(audioIn)
            ex.seekTo(clipStart, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val buffer = ByteBuffer.allocate(8 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            val end = base + endUs
            while (true) {
                val size = ex.readSampleData(buffer, 0)
                if (size < 0) break
                val t = ex.sampleTime
                val track = ex.sampleTrackIndex
                if (t > end) { if (track == videoIn) break; ex.advance(); continue }
                if (t >= clipStart) {
                    val out = if (track == videoIn) videoOut else if (track == audioIn) audioOut else -1
                    if (out >= 0) {
                        info.set(0, size, t - clipStart,
                            if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        muxer.writeSampleData(out, buffer, info)
                    }
                }
                ex.advance()
            }
            muxer.stop(); muxer.release()
            clipStart - base
        } catch (e: Exception) {
            android.util.Log.w("Zoomify", "Live Photo: trimming the clip failed", e)
            null
        } finally { ex.release() }
    }

    /**
     * MegaCam Lab, Live Photo: turns the saved JPEG at [photo] into a Motion Photo (Google's format, used by
     * Google Photos): an XMP block describing the embedded video is inserted after the JPEG's APP segments and
     * the MP4 is appended after the image. [presentationUs] is the photo's moment within the clip.
     */
    fun makeMotionPhoto(context: Context, photo: Uri, clip: File, presentationUs: Long): Boolean = try {
        val resolver = context.contentResolver
        val jpeg = resolver.openInputStream(photo)?.use { it.readBytes() } ?: throw IllegalStateException("no photo")
        require(jpeg.size > 4 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) { "not a JPEG" }
        val video = clip.readBytes()
        val xmp = """<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="MegaCam">""" +
            """<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""" +
            """<rdf:Description rdf:about="" xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"""" +
            """ xmlns:Container="http://ns.google.com/photos/1.0/container/"""" +
            """ xmlns:Item="http://ns.google.com/photos/1.0/container/item/"""" +
            """ GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1"""" +
            """ GCamera:MotionPhotoPresentationTimestampUs="$presentationUs"""" +
            """ GCamera:MicroVideo="1" GCamera:MicroVideoVersion="1" GCamera:MicroVideoOffset="${video.size}"""" +
            """ GCamera:MicroVideoPresentationTimestampUs="$presentationUs">""" +
            """<Container:Directory><rdf:Seq>""" +
            """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/></rdf:li>""" +
            """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="${video.size}" Item:Padding="0"/></rdf:li>""" +
            """</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"""
        val payload = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1) + xmp.toByteArray(Charsets.UTF_8)
        val segLen = payload.size + 2
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (segLen shr 8).toByte(), (segLen and 0xFF).toByte()) + payload
        // Insert after the existing APPn segments (EXIF must stay first).
        var pos = 2
        while (pos + 4 <= jpeg.size && jpeg[pos] == 0xFF.toByte() && (jpeg[pos + 1].toInt() and 0xF0) == 0xE0) {
            val len = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            pos += 2 + len
        }
        resolver.openOutputStream(photo, "wt")?.use { out ->
            out.write(jpeg, 0, pos)
            out.write(app1)
            out.write(jpeg, pos, jpeg.size - pos)
            out.write(video)
        } ?: throw IllegalStateException("can't write")
        true
    } catch (e: Exception) {
        android.util.Log.w("Zoomify", "Live Photo: making the Motion Photo failed", e)
        false
    }

    private fun bitmapWidthForLabel(w: Int, h: Int, cw: Int, ch: Int, keepCrop: Boolean) =
        if (keepCrop) "${cw}×${ch}" else "full res ${w}×${h}"

    /** Copies a finished MP4 into DCIM/MegaCam. */
    fun copyVideoToGallery(context: Context, file: File, name: String): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            putLocation(FOLDER, name, "video/mp4", pending = true)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            publish(context, uri)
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
            putLocation(FOLDER, name, "video/mp4", pending = false)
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
        levelRadians: Float = 0f, cleanColourNoise: Boolean = false, keepCropResolution: Boolean = false,
        portrait: PortraitSettings? = null,
        /** Lab AI Zoom: enlarges the crop (given the sensor's full width and height); null result = don't save. */
        enhance: ((Bitmap, Int, Int) -> Bitmap?)? = null,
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
        // Lab: a digital-zoom crop is kept at its real resolution; enlarging it only makes the grain bigger.
        if (!keepCropResolution && (cropWidth != width || cropHeight != height)) {
            bitmap = Bitmap.createScaledBitmap(region, width, height, true)
            if (bitmap !== region) region.recycle()
        }
        if (!bitmap.isMutable) {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            bitmap.recycle()
            bitmap = copy
        }
        if (cleanColourNoise) ChromaDenoise.apply(bitmap)   // before the look, which would amplify it
        if (enhance != null) {
            // After the noise clean-up (the model would sharpen noise too), before the look and the LUT.
            val better = enhance(bitmap, width, height)
            if (better == null) {
                bitmap.recycle()
                return null
            }
            if (better !== bitmap) {
                bitmap.recycle()
                bitmap = if (better.isMutable) better else better.copy(Bitmap.Config.ARGB_8888, true).also { better.recycle() }
            }
        }
        if (portrait != null) {
            // Lab Portrait: the same lens blur as the preview, worked out on the full photo.
            val segmenter = SegmenterFactory.create(context, stream = false)
            if (segmenter != null) {
                try {
                    val orientation = runCatching { ExifInterface(source.absolutePath).rotationDegrees }.getOrDefault(0)
                    PortraitPhoto.apply(bitmap, orientation, segmenter, portrait.auto, portrait.focus, portrait.strength)
                } catch (e: Throwable) {
                    android.util.Log.w("Zoomify", "Portrait photo failed; saving without it", e)
                } finally {
                    segmenter.close()
                }
            }
        }
        if (levelRadians != 0f) {
            // Horizon lock for photos: rotate the picture level, cropped just enough to hide the corners.
            val w = bitmap.width
            val h = bitmap.height
            val crop = HorizonMath.cropFor(levelRadians.toDouble(), w.toDouble() / h).toFloat()
            val level = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(level).apply {
                translate(w / 2f, h / 2f)
                rotate(-Math.toDegrees(levelRadians.toDouble()).toFloat())
                scale(crop, crop)
                drawBitmap(bitmap, -w / 2f, -h / 2f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            }
            bitmap.recycle()
            bitmap = level
        }
        ColorLookProcessor.apply(bitmap, look, lut)
        val outW = bitmap.width
        val outH = bitmap.height

        val temp = File(context.cacheDir, "$name-processed.jpg")
        FileOutputStream(temp).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 98, it) }
        bitmap.recycle()
        copyExif(source, temp)

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            putLocation(FOLDER, name, "image/jpeg", pending = true)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { out -> temp.inputStream().use { it.copyTo(out) } }
        publish(context, uri)
        temp.delete()
        return uri to if (enhance != null) "AI ${outW}×${outH}" else bitmapWidthForLabel(width, height, cropWidth, cropHeight, keepCropResolution)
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
        if (Build.VERSION.SDK_INT >= 29) {
            context.contentResolver.loadThumbnail(uri, Size(size, size), null)
        } else {
            legacyThumbnail(context, uri, size)
        }
    } catch (e: Exception) {
        null
    }

    /** Android 7–9 (MegaCam Lab only): a frame for videos, a downsampled decode for photos. */
    private fun legacyThumbnail(context: Context, uri: Uri, size: Int): Bitmap? {
        val type = context.contentResolver.getType(uri).orEmpty()
        if (type.startsWith("video/")) {
            val r = MediaMetadataRetriever()
            return try {
                r.setDataSource(context, uri)
                r.getFrameAtTime(0)?.let { scaleDown(it, size) }
            } finally { runCatching { r.release() } }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun scaleDown(b: Bitmap, size: Int): Bitmap {
        val scale = size.toFloat() / minOf(b.width, b.height)
        if (scale >= 1f) return b
        return Bitmap.createScaledBitmap(b, (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true)
    }
}
