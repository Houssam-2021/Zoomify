package com.zoomify.camera

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import java.io.File

/**
 * MegaCam Lab: records the microphone for the whole recording, independently of the camera, so the sound is never
 * cut when the video is recorded in one segment per lens. AAC in an audio-only MP4. [startNanos] is when the first
 * recorded sample was captured (System.nanoTime clock), so the video segments can be placed on the same timeline.
 */
class LabAudioRecorder(private val file: File) {
    @Volatile private var running = false
    private var thread: Thread? = null

    /** System.nanoTime() of the first audio sample, or 0 until known. */
    @Volatile var startNanos = 0L
        private set
    @Volatile var ok = false
        private set

    @SuppressLint("MissingPermission")   // only started when RECORD_AUDIO is granted
    fun start() {
        running = true
        thread = Thread({ run() }, "MegaCamLabAudio").also { it.start() }
    }

    /** Stops and finishes the file; blocks until it's written. */
    fun stop() {
        running = false
        thread?.join(3000)
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun run() {
        val rate = 48_000
        val channelMask = AudioFormat.CHANNEL_IN_MONO
        val minBuf = AudioRecord.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        fun open(source: Int): AudioRecord? = try {
            AudioRecord(source, rate, channelMask, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 8192) * 2)
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED } ?: null
        } catch (e: Exception) { null }
        val record = open(MediaRecorder.AudioSource.CAMCORDER) ?: open(MediaRecorder.AudioSource.MIC)
            ?: run { Log.w("Zoomify", "Lab audio: no microphone"); return }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var muxing = false
        var samplesIn = 0L
        val info = MediaCodec.BufferInfo()
        try {
            codec.start()
            record.startRecording()
            var eosSent = false
            var done = false
            while (!done) {
                if (!eosSent) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex)!!
                        buf.clear()
                        val read = record.read(buf, minOf(buf.capacity(), 8192))
                        if (samplesIn == 0L && read > 0) {
                            // The samples just read were captured roughly one buffer ago.
                            startNanos = System.nanoTime() - (read / 2) * 1_000_000_000L / rate
                        }
                        val ptsUs = samplesIn * 1_000_000L / rate
                        if (read > 0) samplesIn += read / 2
                        if (!running) {
                            codec.queueInputBuffer(inIndex, 0, maxOf(read, 0), ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosSent = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, maxOf(read, 0), ptsUs, 0)
                        }
                    }
                }
                var outIndex = codec.dequeueOutputBuffer(info, 10_000)
                while (outIndex != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxing = true
                    } else if (outIndex >= 0) {
                        val out = codec.getOutputBuffer(outIndex)!!
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (muxing && !config && info.size > 0) muxer.writeSampleData(track, out, info)
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { done = true; break }
                    }
                    outIndex = codec.dequeueOutputBuffer(info, 0)
                }
            }
            ok = muxing && samplesIn > 0
        } catch (e: Exception) {
            Log.w("Zoomify", "Lab audio recording failed", e)
        } finally {
            runCatching { record.stop() }
            record.release()
            runCatching { codec.stop() }
            codec.release()
            if (muxing) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }
}
