package com.zoomify.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

/** How long a frame may wait for the camera to report its applied zoom before drawing anyway. */
private const val APPLIED_ZOOM_WAIT_MS = 25L

/** CameraX effect that routes the preview (and in Cinematic video, the recording) through [ZoomBlurProcessor]. */
class ZoomBlurEffect(targets: Int, processor: ZoomBlurProcessor) :
    CameraEffect(targets, processor.executor, processor, { error -> Log.e(TAG, "Effect error", error) })

/** How one output (preview or recording) is graded. */
data class OutputGrade(
    /** 0 = none, 1 = Zoomify Log -> display, 2 = display -> Zoomify Log (emulated log). */
    val transform: Int = 0,
    val look: Boolean = true,
    val lut: Boolean = false,
    /** Multiplier on the zoom motion blur (Velora bakes 65% of it into Cinematic recordings). */
    val blurScale: Float = 1f,
    /** Horizon lock (rotation + crop). */
    val horizon: Boolean = false,
)

/**
 * OpenGL ES 2 processor between the camera and its outputs. Zero-copy: camera frames arrive as an external
 * texture and are drawn straight into the preview / encoder surfaces, once per camera frame.
 */
class ZoomBlurProcessor : SurfaceProcessor {
    private val thread = HandlerThread("ZoomifyGL").apply { start() }
    private val handler = Handler(thread.looper)
    val executor: Executor = Executor { runnable -> handler.post(runnable) }

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

    private var mainProgram = 0
    private var copyProgram = 0
    private var glassProgram = 0
    private var dummyTexture = 0
    private var lutTexture = 0
    private var lutSize = 0
    private val uniforms = HashMap<String, Int>()
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    private var inputTexture = 0
    private var inputSurfaceTexture: SurfaceTexture? = null
    private val outputs = LinkedHashMap<SurfaceOutput, Target>()
    private val textureMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)

    private class Target(
        val surface: EGLSurface, val isPreview: Boolean, val width: Int, val height: Int,
        val window: android.view.Surface? = null,
        val isVideo: Boolean = false,
    ) {
        val framebuffers = IntArray(2)
        val textures = IntArray(2)
        var index = 0
        var historyReady = false
        var hasHistory = false
    }

    // Written from other threads, read on the GL thread.
    @Volatile private var zoom = 1f
    @Volatile private var velocity = 0f
    @Volatile private var digitalZoom = 1f
    @Volatile private var lensSwitchAt = 0L
    @Volatile var blurStrength = 0.65f
    @Volatile var look = ColorLook.NATURAL
    @Volatile var previewGrade = OutputGrade()
    @Volatile var videoGrade = OutputGrade(blurScale = 0.65f)
    /**
     * Horizon lock: the counter-rotation (radians) for a frame with the given camera timestamp, and the crop that
     * hides the corners. The rotation's direction is corrected per output for the front camera and mirroring.
     */
    @Volatile var horizonSource: ((Long) -> Float)? = null
    @Volatile var horizonCrop = 1f
    /** Horizon lock for photos: crop per frame just enough for the current tilt (video uses the fixed crop). */
    @Volatile var horizonCropDynamic = false
    @Volatile var frontCamera = false
    /** Experimental 3-axis gyro stabiliser (opt-in). When it returns a warp, it also levels the horizon. */
    @Volatile var stabilizer: GyroStabilizer? = null
    /** Gentle sharpening while horizon lock's crop enlarges the picture (0 = off). */
    @Volatile var cropSharpen = 0f
    /** Size of the camera stream feeding the GPU (for diagnostics and the stabiliser). */
    @Volatile var inputWidth = 0
        private set
    @Volatile var inputHeight = 0
        private set
    /** Number of frames drawn to the preview, for the FPS readout. */
    @Volatile var previewFrames = 0L
        private set

    /**
     * Motion-blur samples per pixel (4–8), adapted to how long frames take to draw: a strong blur spreads its taps
     * far apart, which is slow on big (4K) outputs, so the count drops when a frame overruns its time budget and
     * climbs back when there's headroom. The per-pixel jitter keeps fewer taps looking smooth. For diagnostics too.
     */
    @Volatile var blurTaps = 8
        private set
    private var drawCostNs = 0.0
    private var frameIntervalNs = 33_333_333.0
    private var lastFrameTimestamp = 0L
    private var framesSinceTapChange = 0

    private fun adaptBlurTaps(costNs: Long, timestamp: Long) {
        if (lastFrameTimestamp > 0L) {
            val dt = (timestamp - lastFrameTimestamp).toDouble()
            if (dt in 5e6..2e8) frameIntervalNs += (dt - frameIntervalNs) * 0.05
        }
        lastFrameTimestamp = timestamp
        if (blur <= 0f) return   // only frames that actually blur say anything about the blur's cost
        drawCostNs += (costNs - drawCostNs) * 0.2
        if (++framesSinceTapChange < 8) return
        val budget = frameIntervalNs * 0.75
        if (drawCostNs > budget && blurTaps > 4) { blurTaps--; framesSinceTapChange = 0 }
        else if (drawCostNs < budget * 0.45 && blurTaps < 8) { blurTaps++; framesSinceTapChange = 0 }
    }

    /** Video frames sent to the recorder, and the clock jump (ms) seen at the last lens switch, for diagnostics. */
    @Volatile var videoFrames = 0L
    @Volatile var lastVideoClockJumpMs: Long? = null
    private var videoTsOffset = 0L
    private var lastVideoTs = -1L
    private var lastVideoWallNs = 0L

    /**
     * Each camera can stamp its frames with a different clock. When the lens changes during a recording the
     * timestamps would jump (often by hours, or backwards) and the encoder drops every frame after it, freezing the
     * video. Video timestamps are therefore kept continuous: a jump is replaced by the real time that passed.
     * Called when a recording starts, so each recording begins on the camera's own clock.
     */
    fun resetVideoClock() {
        executor.execute { videoTsOffset = 0L; lastVideoTs = -1L; videoFrames = 0L; lastVideoClockJumpMs = null }
    }

    private fun continuousVideoTimestamp(timestamp: Long): Long {
        val wall = System.nanoTime()
        var out = timestamp + videoTsOffset
        if (lastVideoTs >= 0) {
            val expected = lastVideoTs + (wall - lastVideoWallNs)
            if (out <= lastVideoTs || abs(out - expected) > 250_000_000L) {
                lastVideoClockJumpMs = (out - expected) / 1_000_000
                videoTsOffset += expected - out
                out = expected
            }
        }
        lastVideoTs = out
        lastVideoWallNs = wall
        return out
    }

    // GL-thread state.
    private val stabMatrix = FloatArray(16)
    private var blur = 0f
    private var frameCount = 0
    private var released = false
    private var glReady = false

    init {
        handler.post { glReady = initGl() }
    }

    fun updateZoom(zoom: Float, velocity: Float, digitalZoom: Float, wantedCameraZoom: Float = 0f) {
        this.zoom = zoom
        this.velocity = velocity
        this.digitalZoom = digitalZoom
        this.fillWantedZoom = wantedCameraZoom
    }

    /**
     * The camera zoom wanted for the picture (zoom ÷ the lens's base), or 0 when the GPU shouldn't fill the gap to
     * the camera's own zoom. The camera applies a new zoom a few frames after it's requested, so the fill is
     * computed per frame from the zoom the camera reports for that very frame (recordAppliedZoom); computing it
     * from the requested zoom made the picture wobble at every zoom step.
     */
    @Volatile private var fillWantedZoom = 0f
    private val appliedTimes = LongArray(32)
    private val appliedRatios = FloatArray(32)
    private var appliedHead = 0
    private var appliedCount = 0

    /** True once the camera has reported the zoom it applied (CaptureResult.CONTROL_ZOOM_RATIO). */
    @Volatile var appliedZoomReported = false
        private set

    /** Called from the camera's capture callback with each frame's sensor timestamp and applied zoom ratio. */
    fun recordAppliedZoom(timestampNs: Long, ratio: Float) = synchronized(appliedTimes) {
        appliedTimes[appliedHead] = timestampNs
        appliedRatios[appliedHead] = ratio
        appliedHead = (appliedHead + 1) % appliedTimes.size
        if (appliedCount < appliedTimes.size) appliedCount++
        appliedZoomReported = true
    }

    private fun appliedZoomAt(timestampNs: Long): Float? = synchronized(appliedTimes) {
        for (i in 0 until appliedCount) {
            val j = (appliedHead - 1 - i + appliedTimes.size) % appliedTimes.size
            if (abs(appliedTimes[j] - timestampNs) < 2_000_000L) return appliedRatios[j]
        }
        null
    }

    private fun latestAppliedZoom(): Float? = synchronized(appliedTimes) {
        if (appliedCount == 0) null else appliedRatios[(appliedHead - 1 + appliedTimes.size) % appliedTimes.size]
    }

    private var pendingFrame = 0L

    fun triggerLensSwitch() {
        lensSwitchAt = SystemClock.uptimeMillis()
    }

    /** Uploads (or clears, with null) the LUT used by grades with `lut = true`. */
    fun setLut(lut: Lut?) {
        handler.post {
            if (!glReady) return@post
            makeCurrent(pbuffer)
            if (lut == null) {
                lutSize = 0
                return@post
            }
            val n = lut.size
            val bytes = ByteBuffer.allocateDirect(n * n * n * 4).order(ByteOrder.nativeOrder())
            // Atlas: n slices (blue) side by side, each n x n (red across, green down).
            for (g in 0 until n) for (b in 0 until n) for (r in 0 until n) {
                val i = ((b * n + g) * n + r) * 3
                bytes.put((lut.data[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                bytes.put((lut.data[i + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                bytes.put((lut.data[i + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                bytes.put(255.toByte())
            }
            bytes.position(0)
            if (lutTexture == 0) {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                lutTexture = ids[0]
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexture)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, n * n, n, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
            setTextureParameters(GLES20.GL_TEXTURE_2D)
            lutSize = n
        }
    }

    fun release() {
        handler.post {
            released = true
            for (output in outputs.keys.toList()) removeOutput(output)
            inputSurfaceTexture?.release()
            inputSurfaceTexture = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            thread.quitSafely()
        }
    }

    // region SurfaceProcessor

    override fun onInputSurface(request: SurfaceRequest) {
        if (released || !glReady) {
            request.willNotProvideSurface()
            return
        }
        makeCurrent(pbuffer)
        val texture = createExternalTexture()
        val surfaceTexture = SurfaceTexture(texture)
        surfaceTexture.setDefaultBufferSize(request.resolution.width, request.resolution.height)
        inputWidth = request.resolution.width
        inputHeight = request.resolution.height
        val surface = Surface(surfaceTexture)
        surfaceTexture.setOnFrameAvailableListener({ drawFrame(it) }, handler)
        inputSurfaceTexture = surfaceTexture
        inputTexture = texture
        request.provideSurface(surface, executor) {
            surfaceTexture.setOnFrameAvailableListener(null)
            surfaceTexture.release()
            surface.release()
            makeCurrent(pbuffer)
            GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            if (inputSurfaceTexture === surfaceTexture) {
                inputSurfaceTexture = null
                inputTexture = 0
            }
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released || !glReady) {
            surfaceOutput.close()
            return
        }
        val surface = surfaceOutput.getSurface(executor) { event ->
            if (event.eventCode == SurfaceOutput.Event.EVENT_REQUEST_CLOSE) removeOutput(surfaceOutput)
        }
        // A lens switch during a recording rebinds the camera while the recorder keeps the same input surface. If
        // the previous output for that surface hasn't been closed yet, release it first: a window surface can only
        // have one EGL surface at a time.
        outputs.entries.filter { it.value.window === surface }.map { it.key }.forEach(::removeOutput)
        val eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "Could not create an EGL surface for ${surfaceOutput.size}")
            surfaceOutput.close()
            return
        }
        val isPreview = (surfaceOutput.targets and CameraEffect.PREVIEW) != 0
        val isVideo = (surfaceOutput.targets and CameraEffect.VIDEO_CAPTURE) != 0
        outputs[surfaceOutput] = Target(eglSurface, isPreview, surfaceOutput.size.width, surfaceOutput.size.height, surface, isVideo)
    }

    // endregion

    private fun removeOutput(output: SurfaceOutput) {
        outputs.remove(output)?.let { target ->
            makeCurrent(pbuffer)
            if (target.hasHistory) {
                GLES20.glDeleteFramebuffers(2, target.framebuffers, 0)
                GLES20.glDeleteTextures(2, target.textures, 0)
            }
            EGL14.eglDestroySurface(display, target.surface)
        }
        output.close()
    }

    private fun drawFrame(surfaceTexture: SurfaceTexture) {
        if (released || surfaceTexture !== inputSurfaceTexture) return
        makeCurrent(pbuffer)
        surfaceTexture.updateTexImage()
        if (outputs.isEmpty()) return
        surfaceTexture.getTransformMatrix(textureMatrix)
        val timestamp = surfaceTexture.timestamp
        pendingFrame = timestamp
        renderFrame(timestamp, SystemClock.uptimeMillis())
    }

    /**
     * Draws the latched camera frame. When the GPU fills the gap to the camera's zoom, it waits briefly (at most
     * APPLIED_ZOOM_WAIT_MS) for the camera to report which zoom this frame was captured with.
     */
    private fun renderFrame(timestamp: Long, arrivedAt: Long) {
        if (released || pendingFrame != timestamp || outputs.isEmpty()) return
        val wanted = fillWantedZoom
        var applied = if (wanted > 0f) appliedZoomAt(timestamp) else null
        if (wanted > 0f && applied == null) {
            if (SystemClock.uptimeMillis() - arrivedAt < APPLIED_ZOOM_WAIT_MS) {
                handler.postDelayed({ renderFrame(timestamp, arrivedAt) }, 2)
                return
            }
            applied = latestAppliedZoom()
        }
        pendingFrame = 0L
        makeCurrent(pbuffer)

        // Velora's blur: strength * |d log2(zoom) / dt| * 0.07, capped at 0.23. Released a little more gently.
        val speed = abs(velocity)
        val sinceSwitch = (SystemClock.uptimeMillis() - lensSwitchAt) / 1000f
        val pulse = if (lensSwitchAt > 0L && sinceSwitch in 0f..0.6f) exp(-sinceSwitch / 0.14f) else 0f
        val targetBlur = maxOf(min(0.23f, blurStrength * speed * 0.07f) + pulse * 0.03f, cutBlur * 0.2f)
        blur += (targetBlur - blur) * (if (targetBlur > blur) 0.7f else 0.4f)
        if (blur < 0.002f) blur = 0f
        frameCount++
        val seed = (frameCount % 64) * 0.618034f
        val digital = if (wanted > 0f && applied != null && applied > 0f) maxOf(1f, wanted / applied) else digitalZoom
        val horizon = horizonSource?.invoke(timestamp) ?: 0f
        if (horizonCropDynamic) horizonCrop = HorizonMath.cropFor(horizon.toDouble(), 16.0 / 9.0).toFloat()
        val texDet = det2(textureMatrix)
        val warp = stabilizerWarp(timestamp, digital)

        val drawStart = System.nanoTime()
        for ((output, target) in outputs) {
            output.updateTransformMatrix(outputMatrix, textureMatrix)
            if (!EGL14.eglMakeCurrent(display, target.surface, target.surface, context)) continue
            // An output is mirrored if its transform flips handedness relative to the camera texture's own.
            val mirrored = det2(outputMatrix) * texDet < 0f
            val angle = horizon * HorizonMath.outputSign(frontCamera, mirrored)
            if (target.isPreview) {
                drawPreview(target, digital, previewGrade, pulse * 0.75f, seed, angle, warp)
                previewFrames++
            } else {
                val grade = videoGrade
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                drawCamera(target.width, target.height, digital, blur * grade.blurScale, grade, 0f, seed, dummyTexture, angle, warp)
                EGLExt.eglPresentationTimeANDROID(display, target.surface, continuousVideoTimestamp(timestamp))
                drawWatermark(target)
                EGL14.eglSwapBuffers(display, target.surface)
                videoFrames++
            }
        }
        adaptBlurTaps(System.nanoTime() - drawStart, timestamp)
    }

    /** Determinant of the 2D (upper-left) part of a column-major 4x4 matrix. */
    private fun det2(m: FloatArray): Float = m[0] * m[5] - m[4] * m[1]

    /**
     * The experimental gyro stabiliser's warp for this frame (null when it's off): computed once per frame from the
     * edge points of the video output (or the preview), so both outputs get the same, edge-safe correction.
     */
    private fun stabilizerWarp(timestamp: Long, digital: Float): FloatArray? {
        val stab = stabilizer ?: return null
        if (!stab.running || !(videoGrade.horizon || previewGrade.horizon)) return null
        val entry = outputs.entries.firstOrNull { !it.value.isPreview } ?: outputs.entries.firstOrNull() ?: return null
        entry.key.updateTransformMatrix(stabMatrix, textureMatrix)
        val scale = 1f / (horizonCrop * maxOf(1f, digital))
        val corners = FloatArray(16)
        var i = 0
        for ((u, v) in EDGE_POINTS) {
            val px = 0.5f + (u - 0.5f) * scale
            val py = 0.5f + (v - 0.5f) * scale
            corners[i++] = stabMatrix[0] * px + stabMatrix[4] * py + stabMatrix[12]
            corners[i++] = stabMatrix[1] * px + stabMatrix[5] * py + stabMatrix[13]
        }
        return stab.frameWarp(timestamp, inputWidth, inputHeight, corners)
    }

    private fun drawPreview(
        target: Target, digital: Float, grade: OutputGrade, mix: Float, seed: Float, angle: Float, warp: FloatArray?,
    ) {
        ensureHistory(target)
        val current = target.index
        val previous = 1 - current

        // Pass 1: camera (+ blur, grade, lens-switch cross-fade) into this frame's history texture.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.framebuffers[current])
        drawCamera(target.width, target.height, digital, blur * grade.blurScale, grade,
            if (target.historyReady) mix else 0f, seed, target.textures[previous], angle, warp)

        // Pass 2: copy to the screen.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, target.width, target.height)
        GLES20.glUseProgram(copyProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target.textures[current])
        GLES20.glUniform1i(uniform(copyProgram, "uTexture"), 0)
        drawQuad(copyProgram)
        drawWatermark(target)
        EGL14.eglSwapBuffers(display, target.surface)

        target.index = previous
        target.historyReady = true
    }

    private fun drawCamera(
        width: Int, height: Int, digital: Float, blur: Float, grade: OutputGrade,
        historyMix: Float, seed: Float, historyTexture: Int, angle: Float, warp: FloatArray?,
    ) {
        val p = mainProgram
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(p)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inputTexture)
        GLES20.glUniform1i(uniform(p, "uCamera"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, historyTexture)
        GLES20.glUniform1i(uniform(p, "uHistory"), 1)
        val lutOn = grade.lut && lutSize > 0
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (lutOn) lutTexture else dummyTexture)
        GLES20.glUniform1i(uniform(p, "uLut"), 2)

        GLES20.glUniformMatrix4fv(uniform(p, "uTexMatrix"), 1, false, outputMatrix, 0)
        GLES20.glUniform1f(uniform(p, "uDigitalZoom"), maxOf(1f, digital))
        GLES20.glUniform1f(uniform(p, "uBlur"), blur)
        GLES20.glUniform1f(uniform(p, "uTaps"), blurTaps.toFloat())
        GLES20.glUniform1f(uniform(p, "uHistoryMix"), historyMix)
        GLES20.glUniform1f(uniform(p, "uSeed"), seed)
        GLES20.glUniform1f(uniform(p, "uTransform"), grade.transform.toFloat())
        val currentLook = look
        GLES20.glUniform1f(uniform(p, "uSaturation"), if (grade.look) currentLook.saturation else 1f)
        GLES20.glUniform1f(uniform(p, "uShaped"), if (grade.look && currentLook.shaped) 1f else 0f)
        GLES20.glUniform1f(uniform(p, "uLutOn"), if (lutOn) 1f else 0f)
        GLES20.glUniform1f(uniform(p, "uLutSize"), maxOf(2, lutSize).toFloat())
        val stabOn = grade.horizon && warp != null
        // With the gyro stabiliser, levelling is part of its warp; otherwise horizon lock rotates the output.
        GLES20.glUniform1f(uniform(p, "uAngle"), if (grade.horizon && !stabOn) angle else 0f)
        GLES20.glUniform1f(uniform(p, "uStabOn"), if (stabOn) 1f else 0f)
        if (stabOn) {
            GLES20.glUniformMatrix3fv(uniform(p, "uStabTop"), 1, false, warp!!, 0)
            GLES20.glUniformMatrix3fv(uniform(p, "uStabBottom"), 1, false, warp, 9)
        }
        GLES20.glUniform1f(uniform(p, "uSharpen"), if (grade.horizon && blur <= 0f) cropSharpen else 0f)
        GLES20.glUniform2f(uniform(p, "uPixel"), 1.5f / width, 1.5f / height)
        GLES20.glUniform1f(uniform(p, "uCrop"), if (grade.horizon) horizonCrop else 1f)
        GLES20.glUniform1f(uniform(p, "uAspect"), width.toFloat() / height.toFloat())
        drawQuad(p)
    }

    /**
     * MegaCam Lab: a liquid-glass pill burned into the recording (bottom centre), e.g. "Galaxy A36 · 1080p · 30 fps
     * · MegaCam". Drawn on outputs that feed the video; null = off. The area behind the pill is copied from the
     * frame just drawn and refracted/blurred in the pill, like the zoom slider's glass.
     */
    @Volatile var watermarkText: String? = null
    /** How far the video buffer is turned from the picture as played back: 0, 1 = 90°, 2 = 180°, -1 = 270°. */
    @Volatile var watermarkRotation = 0
    /** Lab: 1 = blur the whole frame (the lens-switch cut in a recording), 0 = clear. Eased in drawFrame. */
    @Volatile var cutBlur = 0f
    private var pillTextTexture = 0
    private var pillTextKey = ""
    private var pillWidth = 0
    private var pillHeight = 0
    private var behindTexture = 0
    private var behindWidth = 0
    private var behindHeight = 0

    private fun drawWatermark(target: Target) {
        val text = watermarkText ?: return
        if (!target.isVideo || glassProgram == 0) return
        val scale = minOf(target.width, target.height) / 1080f
        // A portrait picture is narrow, so there the pill is made taller (rounder) instead of long and flat.
        val portrait = (watermarkRotation == 1 || watermarkRotation == -1) == (target.width > target.height)
        val key = "$text|${(scale * 100).toInt()}|$portrait"
        if (key != pillTextKey) {
            // Text rendered once with Android's text engine, uploaded as a texture (white on transparent).
            val font = (if (portrait) 36f else 33f) * scale
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.argb(235, 255, 255, 255)   // a touch of transparency
                textSize = font
                typeface = android.graphics.Typeface.create(
                    android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL), 600, false)
                letterSpacing = 0.06f
                setShadowLayer(7f * scale, 0f, 1.5f * scale, android.graphics.Color.argb(140, 0, 0, 0))
            }
            val h = (font * (if (portrait) 3.4f else 2.6f)).toInt().coerceAtLeast(8)
            val w = (paint.measureText(text) + h * 1.3f).toInt().coerceAtMost(maxOf(target.width, target.height) - 8)
            val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            val baseline = h / 2f - (paint.descent() + paint.ascent()) / 2f
            canvas.drawText(text, (w - paint.measureText(text)) / 2f, baseline, paint)
            if (pillTextTexture == 0) {
                val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0); pillTextTexture = ids[0]
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pillTextTexture)
            setTextureParameters(GLES20.GL_TEXTURE_2D)
            android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            bitmap.recycle()
            pillWidth = w; pillHeight = h; pillTextKey = key
        }
        val rot = watermarkRotation
        // On screen the pill is pillWidth x pillHeight; held landscape it lies along a side edge, rotated.
        // rot is how far the buffer is turned from the picture as played back (0, 1 = 90°, 2 = 180°, -1 = 270°);
        // the pill sits at the bottom centre of the picture as viewed.
        val sideways = rot == 1 || rot == -1
        val rw = if (sideways) pillHeight else pillWidth
        val rh = if (sideways) pillWidth else pillHeight
        val margin = (pillHeight * 0.9f + 24f * scale).toInt()
        val x = when (rot) { 1 -> target.width - margin - rw; -1 -> margin; else -> (target.width - rw) / 2 }
        val y = when (rot) { 0 -> margin; 2 -> target.height - margin - rh; else -> (target.height - rh) / 2 }
        // The glass bends light from just outside its rim, so the copy behind it includes a margin.
        val pad = (pillHeight * 0.6f).toInt()
        val bw = rw + 2 * pad
        val bh = rh + 2 * pad
        if (behindTexture == 0) {
            val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0); behindTexture = ids[0]
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, behindTexture)
        if (behindWidth != bw || behindHeight != bh) {
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, bw, bh, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            setTextureParameters(GLES20.GL_TEXTURE_2D)
            behindWidth = bw; behindHeight = bh
        }
        val sx = maxOf(0, x - pad); val sy = maxOf(0, y - pad)
        val ex = minOf(target.width, x + rw + pad); val ey = minOf(target.height, y + rh + pad)
        if (ex > sx && ey > sy) {
            GLES20.glCopyTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, sx - (x - pad), sy - (y - pad), sx, sy, ex - sx, ey - sy)
        }
        GLES20.glViewport(x, y, rw, rh)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(glassProgram)
        GLES20.glUniform1i(uniform(glassProgram, "uBehind"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pillTextTexture)
        GLES20.glUniform1i(uniform(glassProgram, "uText"), 1)
        GLES20.glUniform2f(uniform(glassProgram, "uSize"), pillWidth.toFloat(), pillHeight.toFloat())
        GLES20.glUniform1f(uniform(glassProgram, "uPad"), pad.toFloat())
        GLES20.glUniform1f(uniform(glassProgram, "uScale"), scale)
        GLES20.glUniform1f(uniform(glassProgram, "uRot"), rot.toFloat())
        drawQuad(glassProgram)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glViewport(0, 0, target.width, target.height)
    }

    private fun drawQuad(program: Int) {
        val location = GLES20.glGetAttribLocation(program, "aPosition")
        GLES20.glEnableVertexAttribArray(location)
        GLES20.glVertexAttribPointer(location, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(location)
    }

    private fun ensureHistory(target: Target) {
        if (target.hasHistory) return
        GLES20.glGenTextures(2, target.textures, 0)
        GLES20.glGenFramebuffers(2, target.framebuffers, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target.textures[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, target.width, target.height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            setTextureParameters(GLES20.GL_TEXTURE_2D)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.framebuffers[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, target.textures[i], 0)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        target.hasHistory = true
        target.historyReady = false
    }

    // region GL setup

    private fun initGl(): Boolean {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0) return false
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) return false
        pbuffer = EGL14.eglCreatePbufferSurface(display, config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        makeCurrent(pbuffer)

        mainProgram = buildProgram(VERTEX_SHADER, CAMERA_SHADER)
        copyProgram = buildProgram(VERTEX_SHADER, COPY_SHADER)
        glassProgram = buildProgram(VERTEX_SHADER, GLASS_PILL_SHADER)   // optional: 0 just means no watermark
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        dummyTexture = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dummyTexture)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(4))
        setTextureParameters(GLES20.GL_TEXTURE_2D)
        return mainProgram != 0 && copyProgram != 0
    }

    private fun makeCurrent(surface: EGLSurface) {
        EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        setTextureParameters(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        return ids[0]
    }

    private fun setTextureParameters(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun uniform(program: Int, name: String): Int =
        uniforms.getOrPut("$program:$name") { GLES20.glGetUniformLocation(program, name) }

    private fun buildProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        if (vertex == 0 || fragment == 0) return 0
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Program link failed: ${GLES20.glGetProgramInfoLog(program)}")
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    // endregion

    private companion object {
        /** Output corners and edge midpoints, checked so the stabiliser never shows a frame edge. */
        val EDGE_POINTS = listOf(0f to 0f, 0.5f to 0f, 1f to 0f, 1f to 0.5f, 1f to 1f, 0.5f to 1f, 0f to 1f, 0f to 0.5f)

        const val VERTEX_SHADER = """
attribute vec4 aPosition;
varying vec2 vUv;
void main() {
    gl_Position = aPosition;
    vUv = aPosition.xy * 0.5 + 0.5;
}
"""

        /**
         * The info pill, with the same liquid glass as the zoom bar's lens (LiquidGlass.kt, glassLens): the centre
         * slightly magnified, the rim bent outward like a thick lens, colours split a little at the edge, a rim
         * light from the top left, then the text (premultiplied, with its soft shadow) on top. Pixel units; GL's
         * y axis points up, so the light comes from (-0.55, +0.85) here.
         */
        const val GLASS_PILL_SHADER = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uBehind;     // the frame behind the pill, with uPad pixels of margin on every side
uniform sampler2D uText;
uniform vec2 uSize;            // pill size, px, along the text
uniform float uPad;
uniform float uScale;          // output size / 1080
uniform float uRot;            // 0 upright, 1 / -1 turned 90°, 2 turned 180°
float sdRound(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + vec2(r);
    return length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}
float pillDist(vec2 p) {
    vec2 h = uSize * 0.5 - vec2(1.0);
    return sdRound(p - uSize * 0.5, h, h.y);
}
vec2 pillNormal(vec2 p) {
    vec2 e = vec2(1.0, 0.0);
    return normalize(vec2(pillDist(p + e.xy) - pillDist(p - e.xy), pillDist(p + e.yx) - pillDist(p - e.yx)) + 1e-4);
}
// Pill uv (along the text, up) <-> buffer uv, for the rotated (landscape) pill.
vec2 toBuffer(vec2 u) {
    if (uRot > 1.5) return vec2(1.0) - u;
    if (uRot > 0.5) return vec2(1.0 - u.y, u.x);
    if (uRot < -0.5) return vec2(u.y, 1.0 - u.x);
    return u;
}
vec2 toPill(vec2 b) {
    if (uRot > 1.5) return vec2(1.0) - b;
    if (uRot > 0.5) return vec2(b.y, 1.0 - b.x);
    if (uRot < -0.5) return vec2(1.0 - b.y, b.x);
    return b;
}
vec3 behind(vec2 p) {
    vec2 big = uSize + vec2(2.0 * uPad);
    return texture2D(uBehind, clamp(toBuffer((p + vec2(uPad)) / big), 0.0, 1.0)).rgb;
}
vec3 rimLight(float d, vec2 n, float strength) {
    float rim = 1.0 - smoothstep(0.0, 3.0 * uScale, abs(d + 1.5 * uScale));
    float light = clamp(dot(n, normalize(vec2(-0.55, 0.85))), 0.0, 1.0);
    float back = clamp(dot(n, normalize(vec2(0.55, -0.85))), 0.0, 1.0);
    return vec3(rim * strength * (0.22 + 0.6 * light + 0.25 * back));
}
void main() {
    vec2 pu = toPill(vUv);
    vec2 p = pu * uSize;
    float d = pillDist(p);
    if (d > 1.0) discard;
    vec2 c = uSize * 0.5;
    float r = uSize.y * 0.5;
    float inside = clamp(-d / (r * 0.95), 0.0, 1.0);
    float k = (1.0 - inside) * (1.0 - inside);
    vec2 n = pillNormal(p);
    // Lens distortion: magnified, barrel-bulged centre and a rim bent strongly outward.
    vec2 rel = (p - c) / vec2(uSize.x * 0.5, r);
    float bulge = 1.0 - 0.10 * dot(rel, rel);
    vec2 q = c + (p - c) * bulge / 1.16 + n * k * r * 0.8;
    // Chromatic aberration: red and blue pulled apart, strongest at the rim, a little across the whole glass.
    float ca = (k * 6.0 + 1.0) * uScale;
    vec3 col = vec3(behind(q - n * ca - vec2(ca * 0.5, 0.0)).r, behind(q).g, behind(q + n * ca + vec2(ca * 0.5, 0.0)).b);
    col = mix(col, vec3(1.0), 0.06);
    col += rimLight(d, n, 1.1);
    col += vec3(k * 0.06);
    vec4 t = texture2D(uText, vec2(pu.x, 1.0 - pu.y));   // premultiplied: soft white text + shadow
    col = col * (1.0 - t.a) + t.rgb;
    gl_FragColor = vec4(col, (1.0 - smoothstep(-1.0, 1.0, d)) * 0.94);
}
"""

        // Zoomify Log constants: C = 0.03, L0 = log2(C), L1 = log2(1 + C). Keep in sync with ZoomifyLog.kt.
        const val CAMERA_SHADER = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;
uniform samplerExternalOES uCamera;
uniform sampler2D uHistory;
uniform sampler2D uLut;
uniform mat4 uTexMatrix;
uniform float uDigitalZoom;
uniform float uBlur;
uniform float uHistoryMix;
uniform float uSeed;
uniform float uTaps;
uniform float uTransform;
uniform float uSaturation;
uniform float uShaped;
uniform float uLutOn;
uniform float uLutSize;
uniform float uAngle;
uniform float uCrop;
uniform float uAspect;
uniform float uStabOn;
uniform mat3 uStabTop;
uniform mat3 uStabBottom;
uniform float uSharpen;
uniform vec2 uPixel;

const float LOG_C = 0.03;
const float LOG_L0 = -5.058894;
const float LOG_L1 = 0.042644;

vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
vec3 toGamma(vec3 c) { return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2)); }

// Output position -> camera texture: horizon-lock rotation + crop, then digital zoom, then CameraX's transform.
vec3 cameraAt(vec2 uv) {
    vec2 d = (uv - vec2(0.5)) * vec2(uAspect, 1.0);
    float s = sin(-uAngle);
    float c = cos(-uAngle);
    d = vec2(c * d.x - s * d.y, s * d.x + c * d.y);
    vec2 p = vec2(0.5) + d / vec2(uAspect, 1.0) / (uCrop * uDigitalZoom);
    vec2 tex = (uTexMatrix * vec4(p, 0.0, 1.0)).xy;
    if (uStabOn > 0.5) {
        // Gyro stabiliser: virtual (steady, level) camera -> real camera, per sensor row (rolling shutter).
        vec3 m = (uStabTop + uStabBottom) * 0.5 * vec3(tex, 1.0);
        float row = clamp(m.y / m.z, 0.0, 1.0);
        vec3 h = (uStabTop * (1.0 - row) + uStabBottom * row) * vec3(tex, 1.0);
        tex = h.xy / h.z;
    }
    return toLinear(texture2D(uCamera, tex).rgb);
}

vec3 linToLog(vec3 x) { return 0.06 + 0.88 * (log2(max(x, vec3(0.0)) + LOG_C) - LOG_L0) / (LOG_L1 - LOG_L0); }
vec3 logToLin(vec3 y) { return exp2(((y - 0.06) / 0.88) * (LOG_L1 - LOG_L0) + LOG_L0) - LOG_C; }
vec3 rolloff(vec3 x) { x = max(x, vec3(0.0)); return x * (1.0 + x / 16.0) / (1.0 + x); }
vec3 logToDisplay(vec3 y) {
    vec3 c = toGamma(clamp(rolloff(logToLin(y) * 2.0), 0.0, 1.0));
    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
    return mix(vec3(l), c, 1.05);
}

vec3 applyLut(vec3 c) {
    float n = uLutSize;
    vec3 s = clamp(c, 0.0, 1.0) * (n - 1.0);
    float b0 = floor(s.b);
    float b1 = min(b0 + 1.0, n - 1.0);
    vec2 rg = s.rg + 0.5;
    vec3 c0 = texture2D(uLut, vec2((b0 * n + rg.x) / (n * n), rg.y / n)).rgb;
    vec3 c1 = texture2D(uLut, vec2((b1 * n + rg.x) / (n * n), rg.y / n)).rgb;
    return mix(c0, c1, s.b - b0);
}

void main() {
    vec2 center = vec2(0.5);
    vec3 color;
    if (uBlur <= 0.0) {
        color = cameraAt(vUv);
        if (uSharpen > 0.0) {
            // Horizon lock enlarges the picture ~2x: a gentle unsharp mask restores some of the lost crispness.
            vec3 around = cameraAt(vUv + vec2(uPixel.x, 0.0)) + cameraAt(vUv - vec2(uPixel.x, 0.0))
                + cameraAt(vUv + vec2(0.0, uPixel.y)) + cameraAt(vUv - vec2(0.0, uPixel.y));
            color = max(color + (color - around * 0.25) * uSharpen, vec3(0.0));
        }
    } else {
        // Velora's symmetric radial blur (taps from -0.5 to +0.5 along the ray, centre-weighted),
        // in linear light and jittered per pixel so it streaks smoothly instead of ghosting.
        float noise = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))) + uSeed);
        vec3 acc = vec3(0.0);
        float weightSum = 0.0;
        for (int i = 0; i < 8; i++) {
            if (float(i) >= uTaps) break;
            float phase = (float(i) + noise) / uTaps - 0.5;
            float w = 1.0 - abs(phase) * 0.65;
            acc += cameraAt(center + (vUv - center) * (1.0 + phase * uBlur)) * w;
            weightSum += w;
        }
        color = acc / weightSum;
    }

    vec3 c = toGamma(color);
    if (uTransform > 1.5) {
        c = linToLog(toLinear(c) * 0.5);
    } else if (uTransform > 0.5) {
        c = logToDisplay(c);
    }

    // Velora colour science.
    float luminance = dot(c, vec3(0.2126, 0.7152, 0.0722));
    c = mix(vec3(luminance), c, uSaturation);
    if (uShaped > 0.5) {
        c *= vec3(1.004, 0.998, 0.992);
        c = mix(c, c * (0.93 + 0.12 * c), 0.26);
        c *= vec3(1.014, 1.004, 0.991);
    }
    if (uLutOn > 0.5) c = applyLut(c);
    c = clamp(c, 0.0, 1.0);

    if (uHistoryMix > 0.0) {
        c = mix(c, texture2D(uHistory, vUv).rgb, uHistoryMix);
    }
    gl_FragColor = vec4(c, 1.0);
}
"""

        const val COPY_SHADER = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTexture;
void main() {
    gl_FragColor = texture2D(uTexture, vUv);
}
"""
    }
}

private const val TAG = "Zoomify"
