package com.zoomify.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.SessionConfig
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import com.zoomify.camera.ui.presetLabel
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class LastCapture(val uri: Uri, val isVideo: Boolean)

enum class VideoProfile(val label: String) { STANDARD("Standard"), HDR("HDR 10-bit"), LOG("MegaCam Log") }
enum class Stabilization(val label: String) { OFF("Off"), STANDARD("Standard"), HORIZON_LOCK("Horizon lock") }
enum class LutTarget(val label: String) { PREVIEW("Preview only"), ALL("Preview + captures") }

/** Hold time before horizon lock accepts a new portrait/landscape orientation. */
private const val HORIZON_REORIENT_MS = 900L
/** Unsharp-mask amount while horizon lock's ~2x crop enlarges the picture. */
private const val CROP_SHARPEN = 0.35f

/** Lens switching during a recording (see maybeHopLens). Off: CameraX's recorder froze after the rebind. */
private const val RECORDING_LENS_SWITCH = false

/** Lab: continuous separate sound across lens switches. Off: the instant cut (sound cut with the picture) was preferred. */
private const val UNCUT_SOUND = false

/** Lab: the blur into and out of a lens-switch cut while recording. */
private const val CUT_BLUR_IN_MS = 120L
private const val CUT_BLUR_HOLD_MS = 90L
/** Lab: shortest a lens segment may be before it's stopped; stopped sooner, the encoder may not have kept it. */
private const val MIN_SEGMENT_NS = 1_000_000_000L

/** Live Photo (Lab): seconds of video kept before and after the shot, and the longest idle buffer. */
private const val LIVE_BEFORE_MS = 1500L
private const val LIVE_AFTER_MS = 1500L
private const val LIVE_BUFFER_MAX_MS = 20_000L

/** Lab: where the zoom holds while the ultra-wide starts (just below the 0.97x switch point, so no hop back). */
private const val ULTRA_WIDE_HOLD_ZOOM = 0.95f

/** Stepped camera zoom with GPU fill while zooming (beta.13–15). Off: the zoom felt less elastic. */
private const val STEPPED_CAMERA_ZOOM = false

/** Camera zoom requests while zooming: ~5% steps (in log space), at most one per 100 ms. */
private val ZOOM_STEP_LOG = kotlin.math.ln(1.05f)
private const val ZOOM_REQUEST_INTERVAL_MS = 100L
/** Zooming out, the camera is asked for the zoom this far ahead (s): its latency plus one request interval. */
private const val ZOOM_OUT_LEAD_S = 0.3f
private const val ZOOM_OUT_REQUEST_INTERVAL_MS = 66L

/**
 * Owns CameraX and implements Velora Pro's behaviour natively. All public methods run on the main thread;
 * Compose observes the state properties directly.
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraController(private val activity: ComponentActivity) {

    val previewView = PreviewView(activity).apply {
        // Android 13+: TextureView, so the Liquid Glass RenderEffect can refract the camera image.
        implementationMode = if (android.os.Build.VERSION.SDK_INT >= 33) PreviewView.ImplementationMode.COMPATIBLE
        else PreviewView.ImplementationMode.PERFORMANCE
        scaleType = PreviewView.ScaleType.FILL_CENTER
    }
    val zoomUi = ZoomUiState()

    // region UI state

    var mode by mutableStateOf(CaptureMode.PHOTO); private set
    var lensFacing by mutableIntStateOf(CameraSelector.LENS_FACING_BACK); private set
    var isRecording by mutableStateOf(false); private set
    var recordingStartedAt by mutableLongStateOf(0L); private set
    var photoBusy by mutableStateOf(false); private set
    var flashWhite by mutableStateOf(false); private set
    var countdown by mutableStateOf<Int?>(null); private set
    var thumbnail by mutableStateOf<Bitmap?>(null); private set
    var lastCapture by mutableStateOf<LastCapture?>(null); private set
    var focusPoint by mutableStateOf<Offset?>(null); private set
    var freezeFrame by mutableStateOf<Bitmap?>(null); private set
    /** The zoom the freeze-frame was captured at, so the UI can keep zooming it during a lens hop (Lab). */
    var freezeZoom by mutableFloatStateOf(1f); private set
    /** Lab: burn the glass info pill (phone · resolution · fps · MegaCam) into recordings. */
    var watermarkOn by mutableStateOf(false); private set
    /** Lab: horizon lock in PHOTO and LIVE (level viewfinder; the photo is rotated level and cropped to match). */
    var photoHorizonLock by mutableStateOf(false); private set
    // MegaCam Lab: Portrait (photo and video). Focus 0 = the person .. 1 = the far background.
    var portraitOn by mutableStateOf(false); private set
    var portraitAuto by mutableStateOf(true); private set
    var portraitFocus by mutableStateOf(0f); private set
    var portraitStrength by mutableStateOf(0.6f); private set
    private var liveSegmenter: PortraitSegmenter? = null
    var toast by mutableStateOf<String?>(null)
    var cameraStatus by mutableStateOf("READY"); private set
    var sourceInfo by mutableStateOf("LIVE SOURCE"); private set
    var engineStatus by mutableStateOf("GPU MOTION ENGINE"); private set

    var timerSeconds by mutableIntStateOf(0); private set
    var gridOn by mutableStateOf(false); private set
    var torchOn by mutableStateOf(false); private set

    // Settings (Velora's "Cinematic controls" + additions).
    var blurStrength by mutableFloatStateOf(0.65f); private set
    var smoothness by mutableFloatStateOf(0.65f); private set
    var exposureEv by mutableFloatStateOf(0f); private set
    var videoResolution by mutableStateOf(VideoResolution.UHD); private set
    var bitrate by mutableStateOf(VideoBitrate.B50); private set
    var videoPath by mutableStateOf(VideoPath.CINEMATIC); private set
    var videoProfile by mutableStateOf(VideoProfile.STANDARD); private set
    var stabilization by mutableStateOf(Stabilization.STANDARD); private set
    var colorLook by mutableStateOf(ColorLook.NATURAL); private set
    var lutId by mutableStateOf<String?>(null); private set
    var lutTarget by mutableStateOf(LutTarget.ALL); private set
    var logViewAssist by mutableStateOf(true); private set
    var photoPipeline by mutableStateOf(PhotoPipeline.PROCESSED); private set
    var photoFormat by mutableStateOf(PhotoFormat.JPEG); private set
    var availablePhotoFormats by mutableStateOf(PhotoFormat.entries.toList()); private set
    /** Formats the phone can't produce on any back camera (shown greyed out, with [rawStatus] as the reason). */
    var unsupportedPhotoFormats by mutableStateOf(emptySet<PhotoFormat>()); private set
    /** Plain-language RAW diagnosis for the settings sheet. */
    var rawStatus by mutableStateOf(""); private set
    var previewPerformance by mutableStateOf(PreviewPerformance.AUTO); private set
    var sharpening by mutableStateOf(Sharpening.NATURAL); private set
    var hardwareAssist by mutableStateOf(true); private set
    var mirrorFront by mutableStateOf(true); private set
    var micEnabled by mutableStateOf(true); private set

    // Capabilities of the current camera.
    var hdrSupported by mutableStateOf(false); private set
    var logHardware by mutableStateOf(false); private set
    var stabilizationSupported by mutableStateOf(false); private set
    var hardwareZoomRange by mutableStateOf("1.0–1.0×"); private set
    var effectivePath by mutableStateOf(VideoPath.CINEMATIC); private set
    var frameRate by mutableIntStateOf(30); private set
    var fps60Supported by mutableStateOf(false); private set
    var activeFps by mutableIntStateOf(30); private set
    /** Settings note when this camera limits 4K to fewer fps than chosen (Galaxy A36: 4K only up to 24 fps). */
    var fps4kNote by mutableStateOf(""); private set
    /** Why 60 fps is or isn't available here (from the phone's Camera2 capabilities and the measured rate). */
    var fps60Reason by mutableStateOf(""); private set
    /** The camera's real frame rate, measured from frame timestamps (0 until known). */
    var measuredFps by mutableIntStateOf(0); private set
    /** Frame-rate diagnostics: what was requested, what the camera says it used, and what was measured/recorded. */
    var fpsDiagnostics by mutableStateOf(""); private set
    /** Experimental: gyro 3-axis stabiliser for horizon lock (turns the camera's own EIS/OIS off). */
    var gyroStabilizer by mutableStateOf(false); private set
    var gyroStabilizerAvailable by mutableStateOf(false); private set

    // endregion

    private val mainExecutor = ContextCompat.getMainExecutor(activity)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    /** Lab AI Zoom Enhance: its own thread, so a slow model never holds up the next photo. */
    private val aiExecutor = Executors.newSingleThreadExecutor()
    val aiZoom = AiZoom(activity)
    private val processor = ZoomBlurProcessor()
    private val zoomAnimator = ZoomAnimator { zoom, velocity -> onZoomFrame(zoom, velocity) }
    private val horizonLock = HorizonLock(activity) { crop -> processor.horizonCrop = crop }
    private val fpsMeter = FpsMeter()
    /** 60 fps combinations (camera, size, path, stabilisation) where the camera was measured below 60. */
    private val fps60Failed = mutableSetOf<String>()
    private var fps60Key = ""
    private var bindGeneration = 0
    private val gyroStab = GyroStabilizer(activity)
    /** 60 fps combinations where the camera only reached 60 with its EIS off. */
    private val eisOffFor60 = mutableSetOf<String>()
    private var requestedAeText = "auto"
    private var cameraxRangesText = ""
    @Volatile private var resultAeRange: Range<Int>? = null
    @Volatile private var resultFrameDurationNs = 0L
    @Volatile private var resultExposureNs = 0L
    @Volatile private var resultEis: Int? = null
    @Volatile private var resultOis: Int? = null
    private var lastRecordingFps = ""
    private var horizonActive = false
    private var pendingRotation = -1
    private var pendingSince = 0L

    private val settingsStore = SettingsStore(activity)

    init {
        processor.horizonSource = horizonLock::angleAt
        restoreSettings(settingsStore.load())
    }

    private fun restoreSettings(s: SavedSettings) {
        mode = s.mode
        lensFacing = if (s.frontCamera) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        videoResolution = s.videoResolution
        bitrate = s.bitrate
        frameRate = s.frameRate
        videoPath = s.videoPath
        videoProfile = s.videoProfile
        stabilization = s.stabilization
        gyroStabilizer = s.gyroStabilizer
        colorLook = s.colorLook
        lutId = s.lutId?.takeIf { it in LutLibrary.creativeIds }
        lutTarget = s.lutTarget
        logViewAssist = s.logViewAssist
        photoPipeline = s.photoPipeline
        photoFormat = s.photoFormat
        previewPerformance = s.previewPerformance
        sharpening = s.sharpening
        hardwareAssist = s.hardwareAssist
        mirrorFront = s.mirrorFront
        micEnabled = s.micEnabled
        blurStrength = s.blurStrength
        smoothness = s.smoothness
        timerSeconds = s.timerSeconds
        gridOn = s.gridOn
        watermarkOn = s.watermark
        photoHorizonLock = s.photoHorizon
    }

    /** Saves every user choice (called on each change and when the app goes to the background). */
    fun saveSettings() = settingsStore.save(
        SavedSettings(
            mode = mode, frontCamera = lensFacing == CameraSelector.LENS_FACING_FRONT,
            videoResolution = videoResolution, bitrate = bitrate, frameRate = frameRate, videoPath = videoPath,
            videoProfile = videoProfile, stabilization = stabilization, gyroStabilizer = gyroStabilizer,
            colorLook = colorLook, lutId = lutId, lutTarget = lutTarget, logViewAssist = logViewAssist,
            photoPipeline = photoPipeline, photoFormat = photoFormat, previewPerformance = previewPerformance,
            sharpening = sharpening, hardwareAssist = hardwareAssist, mirrorFront = mirrorFront,
            micEnabled = micEnabled, blurStrength = blurStrength, smoothness = smoothness,
            timerSeconds = timerSeconds, gridOn = gridOn, watermark = watermarkOn, photoHorizon = photoHorizonLock,
        )
    )
    private val vibrator: Vibrator? = activity.getSystemService(Vibrator::class.java)

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var zoomObserver: Observer<ZoomState>? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var started = false

    private var hardwareMinZoom = 1f
    private var hardwareMaxZoom = 1f
    private var mainMaxZoom = 1f
    private var effectActive = false
    private var digitalZoomAllowed = false
    private var currentDigitalZoom = 1f
    private var lastHardwareZoom = -1f
    private var lastHardwareZoomAt = 0L
    private var targetRotation = Surface.ROTATION_0
    private var sensorOrientationDeg = 90
    @Volatile private var lastPhysicalCameraId: String? = null
    @Volatile private var resultZoomRatio: Float? = null
    /** How the phone exposes its back lenses to apps (for diagnostics). */
    private var lensLayoutText = "not checked yet"
    /** Physical lenses the camera actually used while recording, in order (for diagnostics). */
    private val recordingLenses = java.util.Collections.synchronizedList(mutableListOf<String>())
    private var lastRecordingLenses = "none yet"

    // Separate ultra-wide camera (phones that don't put the ultra-wide inside the main logical camera).
    /** Back cameras that aren't fused into the main logical camera: an ultra-wide (< 1x) and/or telephotos (> 1x). */
    /**
     * A lens reached by switching camera. [physicalOf]: a hidden lens inside that logical camera (Lab), opened through
     * it with CameraX's physical-camera selection, for phones that list no separate ultra-wide to apps.
     */
    private data class SeparateLens(val id: String, val ratio: Float, val physicalOf: String? = null)

    private fun lensSelector(lens: SeparateLens): CameraSelector {
        val cameraId = lens.physicalOf ?: lens.id
        val builder = CameraSelector.Builder().addCameraFilter { infos ->
            infos.filter { Camera2CameraInfo.from(it).cameraId == cameraId }
        }
        if (lens.physicalOf != null) builder.setPhysicalCameraId(lens.id)
        return builder.build()
    }
    private var separateLenses: List<SeparateLens> = emptyList()
    /** Native zoom of every telephoto, fused or separate (shown as presets). */
    private var teleRatios: List<Float> = emptyList()
    /** The separate lens currently bound, or null for the main camera. */
    private var activeLens: SeparateLens? = null
    private var videoQualitiesText = "not checked yet (open Video mode)"
    private var videoSizeRetryText = "not tried"

    /** What the current camera session was bound with, so a lens switch during a recording can rebind the same use cases. */
    private class SessionArgs(
        val useCases: List<UseCase>, val effectTargets: Int?, val wantFps: Int?, val forceRange: Range<Int>?,
        val camera2Fps60: Boolean, val measuredBelow60: Boolean,
    )
    private var lastSession: SessionArgs? = null
    private var lensLockNoticeShown = false
    private var mainMinZoom = 1f
    private var lensHopInProgress = false

    private var focusJob: Job? = null
    private var pinchStartZoom = 1f

    private val lensSwitchCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureProgressed(
            session: CameraCaptureSession, request: CaptureRequest, partialResult: CaptureResult,
        ) {
            if (android.os.Build.VERSION.SDK_INT < 30) return
            val ratio = partialResult.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: return
            val ts = partialResult.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            processor.recordAppliedZoom(ts, ratio)
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
        ) {
            result.get(CaptureResult.SENSOR_TIMESTAMP)?.let(fpsMeter::add)
            resultAeRange = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
            result.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { resultFrameDurationNs = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { resultExposureNs = it; gyroStab.exposureNs = it }
            result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.let { gyroStab.rollingShutterSkewNs = it }
            (if (android.os.Build.VERSION.SDK_INT >= 30) result.get(CaptureResult.CONTROL_ZOOM_RATIO) else null)?.let { ratio ->
                gyroStab.zoomRatio = ratio
                resultZoomRatio = ratio
                result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { processor.recordAppliedZoom(it, ratio) }
            }
            val eis = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
            resultEis = eis
            resultOis = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
            // Hardware EIS on (1 = ON, 2 = PREVIEW_STABILIZATION): let it handle small fast shakes.
            horizonLock.cooperativeWithEis = eis == 1 || eis == 2
            if (android.os.Build.VERSION.SDK_INT < 29) return   // Android 7–9 (MegaCam Lab): no physical-lens report
            val id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: return
            if (isRecording && recordingLenses.lastOrNull() != "lens $id") recordingLenses += "lens $id"
            val previous = lastPhysicalCameraId
            if (id != previous) {
                lastPhysicalCameraId = id
                if (previous != null) processor.triggerLensSwitch()
            }
        }
    }

    private val orientationListener = object : OrientationEventListener(activity) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            val rotation = when (orientation) {
                in 45 until 135 -> Surface.ROTATION_270
                in 135 until 225 -> Surface.ROTATION_180
                in 225 until 315 -> Surface.ROTATION_90
                else -> Surface.ROTATION_0
            }
            if (rotation == targetRotation || isRecording) return
            // Hysteresis: only switch once the phone is clearly in the new orientation (within 30° of it), so the
            // orientation (and horizon lock's reference) doesn't flicker when the phone is held near 45°.
            val center = when (rotation) {
                Surface.ROTATION_270 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_90 -> 270; else -> 0
            }
            val off = abs(((orientation - center + 540) % 360) - 180)
            if (off > 30) return
            // Horizon lock: only re-orient after the phone has been held in the new orientation for a moment, so
            // rotating the phone (which horizon lock is meant to absorb) never flips the preview.
            if (horizonActive) {
                val now = SystemClock.elapsedRealtime()
                if (rotation != pendingRotation) { pendingRotation = rotation; pendingSince = now; return }
                if (now - pendingSince < HORIZON_REORIENT_MS || off > 20) return
            }
            targetRotation = rotation
            horizonLock.targetRotation = rotation
            gyroStab.targetRotation = rotation
            imageCapture?.targetRotation = rotation
            videoCapture?.targetRotation = rotation
            processor.portraitRotation = watermarkRotationNow()
        }
    }

    // region Lifecycle

    fun start() {
        if (started) return
        started = true
        orientationListener.enable()
        zoomAnimator.smoothness = smoothness.toDouble()
        processor.blurStrength = blurStrength
        processor.look = colorLook
        lutId?.let { loadLutInBackground(it) }
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                provider = future.get()
                bind(keepZoom = false)
                toast = "Camera ready · 50× zoom unlocked"
            } catch (e: Exception) {
                toast = "Couldn't open the camera: ${e.message}"
            }
        }, mainExecutor)
        activity.lifecycleScope.launch { statusLoop() }
    }

    /** Back in the app: restart the Live Photo buffer (the camera itself resumes with the lifecycle). */
    fun resumeAfterStop() {
        if (started && mode == CaptureMode.LIVE) activity.lifecycleScope.launch { delay(600); startLiveBuffer() }
    }

    fun stopRecordingIfNeeded() {
        stopLiveBuffer()
        if (isRecording) stopRecording()
    }

    fun release() {
        orientationListener.disable()
        horizonLock.stop()
        gyroStab.stop()
        zoomAnimator.stop()
        recording?.stop()
        provider?.unbindAll()
        processor.release()
        ioExecutor.shutdown()
    }

    /** Velora's status pills: camera + source resolution, and the measured preview frame rate. */
    private suspend fun statusLoop() {
        var lastFrames = processor.previewFrames
        var lastTime = SystemClock.elapsedRealtime()
        while (true) {
            delay(1800)
            val frames = processor.previewFrames
            val now = SystemClock.elapsedRealtime()
            val fps = ((frames - lastFrames) * 1000.0 / max(1L, now - lastTime)).roundToInt()
            lastFrames = frames
            lastTime = now
            val size = (if (mode == CaptureMode.VIDEO) videoCapture?.resolutionInfo?.resolution else null)
                ?: preview?.resolutionInfo?.resolution
            val label = when {
                size == null -> ""
                max(size.width, size.height) >= 3800 -> "4K"
                size.width.toLong() * size.height >= 1_800_000 -> "FHD"
                size.width.toLong() * size.height >= 850_000 -> "HD"
                else -> "SD"
            }
            val lens = if (lensFacing == CameraSelector.LENS_FACING_FRONT) "FRONT" else "REAR"
            val measured = fpsMeter.fps().roundToInt()
            measuredFps = measured
            fpsDiagnostics = buildFpsDiagnostics(measured, fps, size)
            val fpsLabel = if (measured > 0) measured else if (mode == CaptureMode.VIDEO) activeFps else 30
            cameraStatus = "$lens · $label $fpsLabel FPS"
            sourceInfo = if (size != null) "LIVE ${size.width} × ${size.height} · $fpsLabel FPS" else "LIVE SOURCE"
            engineStatus = if (effectActive) "PREVIEW $fps FPS" else "DIRECT SENSOR"
        }
    }

    // endregion

    // region Binding

    private fun bind(keepZoom: Boolean) {
        val provider = provider ?: return
        if (isRecording && !segmentSwitch) return
        stopLiveBuffer()
        val previousZoom = zoomAnimator.targetZoom
        val front = lensFacing == CameraSelector.LENS_FACING_FRONT
        val mainSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!provider.hasCamera(mainSelector)) {
            toast = "This camera isn't available."
            return
        }
        if (!front) findSeparateLenses(provider, provider.getCameraInfo(mainSelector)) else {
            separateLenses = emptyList()
            teleRatios = emptyList()
        }
        if (front || activeLens !in separateLenses) activeLens = null

        // RAW: the default (logical) back camera often doesn't offer RAW to apps even when one of the phone's
        // individual cameras does, so look across all of them and use the best one for RAW modes.
        val wantsRaw = mode == CaptureMode.PHOTO && photoFormat.isRaw
        val mainInfo = provider.getCameraInfo(mainSelector)
        val mainHasRaw = hasRaw(mainInfo)
        val rawCameraId = if (front) null else if (mainHasRaw) Camera2CameraInfo.from(mainInfo).cameraId
        else findRawCamera(provider, mainInfo)
        rawStatus = when {
            front -> if (mainHasRaw) "RAW is available on the front camera." else "The front camera doesn't offer RAW."
            mainHasRaw -> "RAW is available on the main camera."
            rawCameraId != null -> "RAW is available on camera $rawCameraId; RAW modes switch to it automatically " +
                "(zoom is limited to that lens)."
            else -> "This phone doesn't give RAW to other apps on any camera, so RAW photos can't be saved here. " +
                "Many mid-range Galaxy phones work this way."
        }
        val useRawCamera = wantsRaw && !front && !mainHasRaw && rawCameraId != null
        if (useRawCamera) activeLens = null
        val lens = activeLens

        val selector = when {
            useRawCamera -> CameraSelector.Builder().addCameraFilter { infos ->
                infos.filter { Camera2CameraInfo.from(it).cameraId == rawCameraId }
            }.build()
            lens != null -> lensSelector(lens)
            else -> mainSelector
        }
        val cameraInfo = provider.getCameraInfo(selector)
        val c2 = Camera2CameraInfo.from(cameraInfo)
        sensorOrientationDeg = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val isVideo = mode == CaptureMode.VIDEO
        val modes = c2.getCameraCharacteristic(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        val curvePoints = c2.getCameraCharacteristic(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
        logHardware = modes?.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) == true && curvePoints >= 32

        val videoCaps = Recorder.getVideoCapabilities(cameraInfo)
        hdrSupported = DynamicRange.HLG_10_BIT in videoCaps.supportedDynamicRanges
        stabilizationSupported = videoCaps.isStabilizationSupported
        val hdr = isVideo && videoProfile == VideoProfile.HDR && hdrSupported
        val log = isVideo && videoProfile == VideoProfile.LOG
        val hardwareLog = log && logHardware
        val horizon = if (isVideo) stabilization == Stabilization.HORIZON_LOCK && !hdr && horizonLock.available
        else BuildConfig.LAB && photoHorizonLock && horizonLock.available
        // Effects need the 8-bit GL path; emulated Log and Horizon lock need it for the recording too.
        effectivePath = when {
            !isVideo -> VideoPath.CINEMATIC
            hdr -> VideoPath.SENSOR_HQ
            (log && !logHardware) || horizon -> VideoPath.CINEMATIC
            else -> videoPath
        }

        // 60 fps: decided from this phone's Camera2 capabilities (AE ranges, stream frame durations at the real
        // sizes, encoder limits), then confirmed by measuring the delivered frame rate after binding.
        val fpsCheck = if (isVideo) FrameRateSupport.check(
            activity, c2.cameraId, videoResolution.size, Size(previewPerformance.width, previewPerformance.height),
        ) else null
        fps60Key = "${c2.cameraId}|$videoResolution|$effectivePath|$stabilization|$previewPerformance|$videoProfile"
        val measuredBelow60 = fps60Key in fps60Failed
        val camera2Fps60 = fpsCheck?.supported == true && !measuredBelow60
        val forceRange = if (isVideo && frameRate == 60 && camera2Fps60) fpsCheck?.aeRange else null
        processor.frontCamera = front
        gyroStabilizerAvailable = gyroStab.available && !front
        val gyroMode = horizon && gyroStabilizer && gyroStabilizerAvailable
        val eisOff60 = isVideo && frameRate == 60 && fps60Key in eisOffFor60
        if (gyroMode) configureGyroStabilizer(c2)
        horizonLock.cameraClockIsRealtime = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME

        // Preview: 16:9 like Velora, sized by "Preview performance".
        val previewBuilder = Preview.Builder().setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(previewPerformance.width, previewPerformance.height),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                    )
                )
                .build()
        )
        configureRepeating(Camera2Interop.Extender(previewBuilder), hardwareLog, curvePoints, forceRange, gyroMode)
        val newPreview = previewBuilder.build()
        newPreview.setSurfaceProvider(previewView.surfaceProvider)
        preview = newPreview

        val useCases = mutableListOf<UseCase>(newPreview)
        var effectTargets: Int? = CameraEffect.PREVIEW
        imageCapture = null
        videoCapture = null

        if (!isVideo) {
            val formats = ImageCapture.getImageCaptureCapabilities(cameraInfo).supportedOutputFormats
            val anyRawJpeg = rawCameraId != null || ImageCapture.OUTPUT_FORMAT_RAW_JPEG in formats
            val anyRaw = rawCameraId != null || ImageCapture.OUTPUT_FORMAT_RAW in formats
            unsupportedPhotoFormats = buildSet {
                if (ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR !in formats) add(PhotoFormat.ULTRA_HDR)
                if (!anyRawJpeg) add(PhotoFormat.RAW)
                if (!anyRaw) add(PhotoFormat.RAW_ONLY)
            }
            if (photoFormat in unsupportedPhotoFormats ||
                (photoFormat == PhotoFormat.RAW && ImageCapture.OUTPUT_FORMAT_RAW_JPEG !in formats) ||
                (photoFormat == PhotoFormat.RAW_ONLY && ImageCapture.OUTPUT_FORMAT_RAW !in formats) ||
                (photoFormat == PhotoFormat.ULTRA_HDR && ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR !in formats)
            ) {
                toast = "${photoFormat.label} isn't available on this camera · saving JPEG"
                photoFormat = PhotoFormat.JPEG
            }
            val fullSensor = photoFormat == PhotoFormat.HIGH_RES || photoFormat == PhotoFormat.RAW ||
                photoFormat == PhotoFormat.RAW_ONLY
            val resolution = ResolutionSelector.Builder()
                .setAspectRatioStrategy(
                    if (fullSensor || BuildConfig.LAB) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                    else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                )
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .apply {
                    if (photoFormat == PhotoFormat.HIGH_RES) {
                        setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                    }
                }
                .build()
            val captureBuilder = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setJpegQuality(100)
                .setTargetRotation(targetRotation)
                .setResolutionSelector(resolution)
            when (photoFormat) {
                PhotoFormat.ULTRA_HDR -> captureBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
                PhotoFormat.RAW -> captureBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
                PhotoFormat.RAW_ONLY -> captureBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW)
                else -> Unit
            }
            val stillExtender = Camera2Interop.Extender(captureBuilder)
            when (sharpening) {
                Sharpening.OFF -> stillExtender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                Sharpening.NATURAL ->
                    stillExtender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                Sharpening.CAMERA -> Unit
            }
            if (BuildConfig.LAB) {
                // The camera's best still noise reduction and colour fringing correction, where offered.
                c2.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                    ?.takeIf { CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in it }?.let {
                        stillExtender.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                    }
                c2.getCameraCharacteristic(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES)
                    ?.takeIf { CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY in it }?.let {
                        stillExtender.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                    }
            }
            val capture = captureBuilder.build()
            imageCapture = capture
            useCases += capture
            digitalZoomAllowed = photoFormat == PhotoFormat.JPEG
        } else {
            val range = if (hdr) DynamicRange.HLG_10_BIT else DynamicRange.SDR
            val wanted = videoResolution.quality
            // Sizes come from the phone's CamcorderProfile list by default. Some phones (Galaxy A36) leave 4K out of
            // it although the camera and the encoder both handle it; then ask the camera + encoder directly.
            val profileQualities = videoCaps.getSupportedQualities(range)
            val codecQualities = runCatching {
                Recorder.getVideoCapabilities(cameraInfo, Recorder.VIDEO_CAPABILITIES_SOURCE_CODEC_CAPABILITIES)
                    .getSupportedQualities(range)
            }.getOrDefault(emptyList())
            val useCodecSource = wanted !in profileQualities && wanted in codecQualities
            val qualities = if (useCodecSource) codecQualities else profileQualities
            val recorderBuilder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(wanted, FallbackStrategy.lowerQualityOrHigherThan(wanted)))
                .setTargetVideoEncodingBitRate(bitrate.mbps * 1_000_000)
            if (useCodecSource) recorderBuilder.setVideoCapabilitiesSource(Recorder.VIDEO_CAPABILITIES_SOURCE_CODEC_CAPABILITIES)
            val recorder = recorderBuilder.build()
            fun names(list: List<Quality>) = list.mapNotNull { q -> VideoResolution.entries.firstOrNull { it.quality == q }?.label }
                .ifEmpty { listOf("none") }.joinToString("/")
            val cameraName = when {
                lens == null -> "main camera ${c2.cameraId}"
                lens.ratio < 1f -> "ultra-wide (camera ${lens.id})"
                else -> "telephoto (camera ${lens.id})"
            }
            videoQualitiesText = "$cameraName · profiles: SDR ${names(videoCaps.getSupportedQualities(DynamicRange.SDR))}" +
                (if (hdrSupported) ", 10-bit HDR ${names(videoCaps.getSupportedQualities(DynamicRange.HLG_10_BIT))}" else "") +
                " · camera+encoder (${range.let { if (it == DynamicRange.SDR) "SDR" else "HDR" }}): ${names(codecQualities)}" +
                if (useCodecSource) " · using camera+encoder sizes" else ""
            if (wanted !in qualities) {
                // Say which camera / profile lacks it: on many phones only the main camera offers 4K to other apps,
                // and 10-bit HDR often stops at 1080p.
                toast = "${videoResolution.label} isn't offered " + when {
                    hdr -> "in 10-bit HDR"
                    lens != null && lens.ratio < 1f -> "by the ultra-wide"
                    lens != null -> "by the telephoto"
                    else -> "by this camera"
                } + " to apps · recording at the closest size"
            }
            val videoBuilder = VideoCapture.Builder(recorder)
                .setDynamicRange(range)
                .setTargetRotation(targetRotation)
                .setMirrorMode(if (mirrorFront) MirrorMode.MIRROR_MODE_ON_FRONT_ONLY else MirrorMode.MIRROR_MODE_OFF)
            // The camera's EIS, except: with the gyro stabiliser (its warp must see raw frames, so EIS/OIS are off),
            // and for 60 fps where this phone only reached 60 with EIS off.
            if (stabilization != Stabilization.OFF && stabilizationSupported && !gyroMode && !eisOff60) {
                videoBuilder.setVideoStabilizationEnabled(true)
            }
            configureRepeating(Camera2Interop.Extender(videoBuilder), hardwareLog, curvePoints, forceRange, gyroMode)
            val capture = videoBuilder.build()
            videoCapture = capture
            useCases += capture
            effectTargets = when {
                hdr -> null
                effectivePath == VideoPath.CINEMATIC -> CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE
                // Lab Portrait blurs the recording too, so the video goes through the GPU like Cinematic does.
                BuildConfig.LAB && portraitOn -> CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE
                else -> CameraEffect.PREVIEW
            }
            digitalZoomAllowed = effectivePath == VideoPath.CINEMATIC
        }
        if (mode == CaptureMode.LIVE) {
            // Live Photo: a 1080p video stream next to the photo one, recorded continuously as a rolling buffer.
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(
                    androidx.camera.video.Quality.FHD,
                    FallbackStrategy.lowerQualityOrHigherThan(androidx.camera.video.Quality.FHD)))
                .setTargetVideoEncodingBitRate(12_000_000)
                .build()
            val live = VideoCapture.Builder(recorder).setTargetRotation(targetRotation).build()
            videoCapture = live
            useCases += live
            effectTargets = CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE
        }

        val wantFps = if (isVideo) frameRate else null
        var boundTargets = effectTargets
        var bound = bindSession(provider, selector, cameraInfo, useCases, effectTargets, wantFps, forceRange, camera2Fps60, measuredBelow60)
            ?: if (effectTargets != null) {
                boundTargets = null
                bindSession(provider, selector, cameraInfo, useCases, null, wantFps, forceRange, camera2Fps60, measuredBelow60)
            } else null
        videoSizeRetryText = "not needed"
        if (BuildConfig.LAB && bound != null && isVideo && videoTooSmall() && wantFps == 30 && forceRange == null) {
            // Lab experiment (Galaxy A36): CameraX drops sizes whose reported top speed is a hair under the fixed
            // 30 fps session range (4K at 29.97 fps), although the camera records 4K/30 for other apps. Retry once
            // without the fixed range; the camera then picks its own 30 fps range.
            val before = videoCapture?.resolutionInfo?.resolution
            val retry = bindSession(provider, selector, cameraInfo, useCases, boundTargets, wantFps, null, camera2Fps60,
                measuredBelow60, fixedRange = false)
            if (retry != null) {
                bound = retry
                val after = videoCapture?.resolutionInfo?.resolution
                videoSizeRetryText = "without the fixed 30 fps range: ${before?.let { "${it.width}×${it.height}" }} → " +
                    "${after?.let { "${it.width}×${it.height}" }}"
            } else {
                videoSizeRetryText = "retry without the fixed range failed to bind"
                bound = bindSession(provider, selector, cameraInfo, useCases, boundTargets, wantFps, forceRange,
                    camera2Fps60, measuredBelow60)
            }
        }
        lastSession = if (bound != null) {
            SessionArgs(useCases.toList(), boundTargets, wantFps, forceRange, camera2Fps60, measuredBelow60)
        } else null
        if (isVideo) {
            fps60Reason = when {
                measuredBelow60 -> "60 fps was tried here but the camera delivered fewer frames, so it's off for this combination."
                fpsCheck?.supported == true -> "Supported: ${fpsCheck.reason}."
                fps60Supported -> "Supported (reported by CameraX for this combination)."
                else -> "Not available: ${fpsCheck?.reason ?: "unknown"}."
            }
            Log.i("Zoomify", "60 fps check for $fps60Key: supported=$fps60Supported active=$activeFps; $fps60Reason")
        }
        if (isVideo && frameRate == 60 && activeFps != 60 && !measuredBelow60) {
            toast = "60 fps isn't supported at ${videoResolution.label} in this mode · recording at $activeFps fps"
        }
        if (bound == null) {
            toast = "Couldn't start the camera."
            return
        }
        if (!effectActive) digitalZoomAllowed = false
        updateGrades(horizon)
        horizonActive = horizon && effectActive
        // Photos crop only as much as the tilt needs (video keeps the fixed full-rotation crop).
        processor.horizonCropDynamic = horizonActive && !isVideo
        pendingRotation = -1
        if (horizonActive && gyroMode) {
            horizonLock.stop()
            processor.horizonCrop = HorizonMath.fullLockCrop(16.0 / 9.0).toFloat()
            processor.stabilizer = gyroStab
            gyroStab.targetRotation = targetRotation
            gyroStab.start()
        } else {
            processor.stabilizer = null
            gyroStab.stop()
            if (horizonActive) horizonLock.start() else horizonLock.stop()
        }
        processor.cropSharpen = if (horizonActive) CROP_SHARPEN else 0f
        onCameraBound(bound, keepZoom, previousZoom)
        fpsMeter.reset()
        val generation = ++bindGeneration
        if (isVideo && activeFps == 60) verify60(generation)
        if (mode == CaptureMode.LIVE) startLiveBuffer()
        maybeShowLensCutNotice()
        processor.portraitRotation = watermarkRotationNow()
        processor.resetPortraitMask()
        applyPortrait()
    }

    /**
     * Lab, phones with a separate ultra-wide (Galaxy A36): the first time VIDEO mode opens, explain that a lens
     * switch while recording joins two pieces, so the sound and the picture skip a moment at each switch.
     */
    var lensCutNotice by mutableStateOf(false); private set
    private val noticePrefs by lazy { activity.getSharedPreferences("zoomify_notices", android.content.Context.MODE_PRIVATE) }

    private fun maybeShowLensCutNotice() {
        if (!BuildConfig.SMOOTH_LENS_HOP || mode != CaptureMode.VIDEO || separateLenses.isEmpty()) return
        if (noticePrefs.getBoolean("lens_cut_notice_seen", false)) return
        lensCutNotice = true
    }

    fun dismissLensCutNotice() {
        lensCutNotice = false
        noticePrefs.edit().putBoolean("lens_cut_notice_seen", true).apply()
    }

    /** Confirms the camera really delivers ~60 distinct frames per second; otherwise falls back to 30 and says so. */
    private fun verify60(generation: Int) {
        val key = fps60Key
        activity.lifecycleScope.launch {
            delay(2500)
            if (generation != bindGeneration) return@launch
            val fps = fpsMeter.fps()
            Log.i("Zoomify", "60 fps verification for $key: measured ${"%.1f".format(Locale.US, fps)} fps")
            val eisWasOn = stabilization != Stabilization.OFF && stabilizationSupported && key !in eisOffFor60 &&
                processor.stabilizer == null
            when {
                fps == 0.0 -> Unit   // no frame timestamps reported; the requested rate stays
                fps >= 55.0 -> Unit
                eisWasOn && !isRecording -> {
                    // Many phones can't run their EIS at 60 fps: try once more with EIS off.
                    eisOffFor60 += key
                    toast = "Only ${fps.roundToInt()} fps with the camera's EIS on · trying 60 fps without it"
                    bind(keepZoom = true)
                }
                else -> {
                    fps60Failed += key
                    if (isRecording) {
                        toast = "The camera is delivering ${fps.roundToInt()} fps, not 60, in this mode"
                    } else {
                        toast = "The camera delivered ${fps.roundToInt()} fps instead of 60 here · using 30 fps"
                        bind(keepZoom = true)
                    }
                }
            }
        }
    }

    /** Sharpening, Log tonemap and the lens-switch callback for the repeating (preview / video) stream. */
    private fun configureRepeating(
        extender: Camera2Interop.Extender<*>, hardwareLog: Boolean, curvePoints: Int, fpsRange: Range<Int>?,
        rawFrames: Boolean = false,
    ) {
        if (rawFrames) {
            // Gyro stabiliser: the frames must move exactly as the gyro says, so no EIS warp and no OIS lens shift.
            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
            extender.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        extender.setSessionCaptureCallback(lensSwitchCallback)
        // 60 fps the phone supports (per Camera2) but CameraX's conservative check doesn't list for this session.
        if (fpsRange != null) extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        if (sharpening != Sharpening.CAMERA) {
            // The stock preview/video sharpening is what makes Velora look over-sharpened (and digital zoom
            // magnifies its halos), so it is switched off for the live stream.
            extender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        }
        if (hardwareLog) {
            extender.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            extender.setCaptureRequestOption(CaptureRequest.TONEMAP_CURVE, ZoomifyLog.tonemapCurve(curvePoints))
        }
    }

    /**
     * Binds with CameraX 1.5's SessionConfig. For video, the frame rate is only set to a range the camera reports
     * as supported for this exact combination (resolution, effects, stabilisation), so 60 fps is offered only
     * where it really works, and the rate is then guaranteed rather than a hint.
     */
    @kotlin.OptIn(androidx.camera.core.ExperimentalSessionConfig::class)
    private fun bindSession(
        provider: ProcessCameraProvider, selector: CameraSelector, cameraInfo: CameraInfo,
        useCases: List<UseCase>, effectTargets: Int?, wantFps: Int?,
        forceRange: Range<Int>?, camera2Fps60: Boolean, measuredBelow60: Boolean,
        fixedRange: Boolean = true,
    ): Camera? = try {
        val effects: List<CameraEffect> =
            if (effectTargets != null) listOf(ZoomBlurEffect(effectTargets, processor)) else emptyList()
        val probe = SessionConfig(useCases = useCases, effects = effects)
        val supported = if (wantFps != null) cameraInfo.getSupportedFrameRateRanges(probe) else emptySet()
        fun fixed(fps: Int) = supported.any { it.lower == fps && it.upper == fps }
        val cameraxFixed60 = fixed(60) && !measuredBelow60
        // A guaranteed CameraX range where it lists one; otherwise 60 fps is requested through Camera2
        // (forceRange, already set on the use cases) when the phone's own capabilities allow it.
        val sessionFps = when {
            wantFps == null || !fixedRange -> null
            wantFps == 24 -> if (fixed(24)) 24 else null
            wantFps == 60 && cameraxFixed60 -> 60
            wantFps == 60 && forceRange != null -> null
            fixed(30) -> 30
            else -> null
        }
        val config = if (sessionFps != null) {
            SessionConfig(useCases = useCases, effects = effects, frameRateRange = Range(sessionFps, sessionFps))
        } else probe
        provider.unbindAll()
        val camera = provider.bindToLifecycle(activity, selector, config)
        effectActive = effects.isNotEmpty()
        if (wantFps != null) fps60Supported = cameraxFixed60 || camera2Fps60
        cameraxRangesText = supported.joinToString { "${it.lower}-${it.upper}" }.ifEmpty { "none" }
        requestedAeText = when {
            wantFps == null -> "auto"
            sessionFps != null -> "$sessionFps-$sessionFps (CameraX session)"
            forceRange != null -> "${forceRange.lower}-${forceRange.upper} (Camera2 request)"
            else -> "auto"
        }
        activeFps = when {
            wantFps == 60 && (cameraxFixed60 || forceRange != null) -> 60
            wantFps == 24 && sessionFps == 24 -> 24
            else -> 30
        }
        camera
    } catch (e: Exception) {
        Log.w("Zoomify", "Binding failed (effect=${effectTargets != null})", e)
        null
    }

    private fun onCameraBound(camera: Camera, keepZoom: Boolean, previousZoom: Float) {
        zoomObserver?.let { observer -> this.camera?.cameraInfo?.zoomState?.removeObserver(observer) }
        this.camera = camera
        lastPhysicalCameraId = null
        lastHardwareZoom = -1f

        val observer = Observer<ZoomState> { state ->
            if (state.minZoomRatio != hardwareMinZoom || state.maxZoomRatio != hardwareMaxZoom) {
                updateZoomRange(state.minZoomRatio, state.maxZoomRatio)
            }
        }
        zoomObserver = observer
        camera.cameraInfo.zoomState.observe(activity, observer)
        val state = camera.cameraInfo.zoomState.value
        updateZoomRange(state?.minZoomRatio ?: 1f, state?.maxZoomRatio ?: 1f)
        // Lab's smooth lens hop: the zoom spring keeps running through the hop instead of jumping to its target.
        if (!(BuildConfig.SMOOTH_LENS_HOP && lensHopInProgress)) zoomAnimator.snapTo(if (keepZoom) previousZoom else 1f)
        applyExposure()
        if (torchOn) camera.cameraControl.enableTorch(true)
        reportVideoSizeFallback()
    }

    /**
     * Tells the user when the camera session gave a smaller video size than chosen. A phone may support 4K yet
     * refuse it next to a separate preview stream (Galaxy A36, Sensor HQ path); the Cinematic path shares one stream.
     */
    private fun videoTooSmall(): Boolean {
        val got = videoCapture?.resolutionInfo?.resolution ?: return false
        return max(got.width, got.height) < videoResolution.width - 64
    }

    /** Camera2 facts about 4K on this camera, for the diagnostics report. */
    private fun video4kFacts(cameraId: String): String = runCatching {
        val manager = activity.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val chars = manager.getCameraCharacteristics(cameraId)
        val level = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "legacy"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "limited"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "full"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "level 3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "external"
            else -> "?"
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val big = map?.getOutputSizes(android.graphics.ImageFormat.PRIVATE)
            ?.filter { it.width >= 3800 && it.height >= 2100 && it.height <= it.width * 9 / 16 + 64 }
            ?.joinToString { size ->
                val ns = map.getOutputMinFrameDuration(android.graphics.ImageFormat.PRIVATE, size)
                "${size.width}×${size.height} max " + if (ns > 0) "%.2f fps".format(Locale.US, 1e9 / ns) else "?"
            }?.ifEmpty { null } ?: "no 4K-class stream"
        val recorderMax = map?.getOutputSizes(android.media.MediaRecorder::class.java)?.maxByOrNull { it.width * it.height }
        "camera $cameraId hardware $level · 16:9 4K streams: $big · largest MediaRecorder size " +
            (recorderMax?.let { "${it.width}×${it.height}" } ?: "?")
    }.getOrDefault("unknown")

    private fun reportVideoSizeFallback() {
        fps4kNote = ""
        if (mode != CaptureMode.VIDEO) return
        val got = videoCapture?.resolutionInfo?.resolution ?: return
        if (!videoTooSmall()) return
        val cameraId = camera?.let { Camera2CameraInfo.from(it.cameraInfo).cameraId }
        val top = cameraId?.let { maxFpsAt(it, videoResolution.width, videoResolution.height) } ?: 0
        // The camera's own limit for this size: e.g. the Galaxy A36 streams 4K to apps at up to 24 fps only.
        if (top in 1 until activeFps) {
            fps4kNote = "This camera gives apps ${videoResolution.label} at up to $top fps: choose ${if (top >= 24) "24" else "$top"} fps " +
                "for ${videoResolution.label}. "
            toast = "${videoResolution.label} on this camera goes up to $top fps · recording ${got.width}×${got.height} at " +
                "$activeFps fps · choose 24 fps in Settings for ${videoResolution.label}"
            return
        }
        toast = "This camera gave ${got.width}×${got.height}, not ${videoResolution.label}, in ${effectivePath.label}" +
            if (effectivePath == VideoPath.SENSOR_HQ) " · try the Cinematic path for ${videoResolution.label}" else ""
    }

    /** The fastest the camera streams a size close to [w]×[h] (same 16:9 class), from Camera2; 0 if unknown. */
    private fun maxFpsAt(cameraId: String, w: Int, h: Int): Int = runCatching {
        val map = activity.getSystemService(android.hardware.camera2.CameraManager::class.java)
            .getCameraCharacteristics(cameraId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return 0
        val sizes = map.getOutputSizes(android.graphics.ImageFormat.PRIVATE)
            ?.filter { it.width >= w - 64 && it.height >= h - 64 && abs(it.width * 9 - it.height * 16) < it.width / 4 }
            .orEmpty()
        sizes.maxOfOrNull { size ->
            val ns = map.getOutputMinFrameDuration(android.graphics.ImageFormat.PRIVATE, size)
            if (ns > 0) (1e9 / ns + 0.5).toInt() else 0
        } ?: 0
    }.getOrDefault(0)

    private fun updateZoomRange(lo: Float, hi: Float) {
        hardwareMinZoom = lo
        hardwareMaxZoom = hi
        val lens = activeLens
        if (lens == null) {
            mainMinZoom = lo
            mainMaxZoom = hi
        }
        val base = lens?.ratio ?: 1f
        val ultraWide = separateLenses.firstOrNull { it.ratio < 1f }
        val longestTele = separateLenses.filter { it.ratio > 1f }.maxOfOrNull { it.ratio }
        val widest = when {
            !hardwareAssist -> 1f
            ultraWide != null -> ultraWide.ratio
            else -> min(1f, mainMinZoom)
        }
        // With a separate telephoto, the optical reach is its native zoom times its own (digital) zoom range.
        val opticalMax = max(mainMaxZoom, if (longestTele != null) longestTele * max(hi, 4f) else 0f)
        val longest = when {
            digitalZoomAllowed -> 50f
            hardwareAssist -> min(50f, opticalMax)
            else -> 1f
        }
        hardwareZoomRange = String.format(Locale.US, "%.1f–%.1f×", widest, min(50f, opticalMax)) +
            if (teleRatios.isNotEmpty()) " (telephoto ${teleRatios.joinToString(", ") { presetLabel(it) }})" else ""
        zoomUi.minZoom = widest
        zoomUi.maxZoom = longest
        zoomUi.presets = buildList {
            if (widest < 0.95f) add((widest * 10).roundToInt() / 10f)
            val values = (listOf(1f, 2f, 5f, 10f, 20f, 50f) + if (hardwareAssist) teleRatios else emptyList())
                .filter { it <= longest + 0.01f }
                .sorted()
            for (v in values) if (none { abs(ln(it / v)) < 0.08f }) add(v)
        }
        zoomAnimator.setRange(widest, longest)
    }

    /**
     * Works out the phone's lenses. Lenses fused into the main logical camera are reached by plain zoom (the
     * smoothest path: the camera switches lenses itself). Lenses exposed only as separate cameras (common on
     * Samsung) get a freeze-frame lens hop. Phones without an ultra-wide or telephoto simply don't get one.
     */
    private fun findSeparateLenses(provider: ProcessCameraProvider, main: CameraInfo) {
        val mainC2 = Camera2CameraInfo.from(main)
        val mainId = mainC2.cameraId
        val mainMin = if (android.os.Build.VERSION.SDK_INT >= 30) {
            mainC2.getCameraCharacteristic(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1f
        } else 1f
        val mainMetric = fovMetric(main)
        if (mainMetric == null) {
            separateLenses = emptyList()
            teleRatios = emptyList()
            return
        }

        // Telephotos inside the main logical camera (reached by zooming the main camera).
        val fusedTele = mutableListOf<Float>()
        var hiddenUltraWide: SeparateLens? = null
        try {
            val manager = activity.getSystemService(android.hardware.camera2.CameraManager::class.java)
            val physicalIds = if (android.os.Build.VERSION.SDK_INT >= 28) {
                manager.getCameraCharacteristics(mainId).physicalCameraIds
            } else emptySet<String>()
            for (id in physicalIds) {
                val ratio = (fovMetric(manager.getCameraCharacteristics(id)) ?: continue) / mainMetric
                if (ratio > 1.6f) fusedTele += ratio
                // Lab: an ultra-wide hidden inside the main camera that its zoom doesn't reach (zoom starts at 1×).
                if (BuildConfig.LAB && ratio < 0.8f && mainMin >= 0.95f &&
                    (hiddenUltraWide == null || ratio < hiddenUltraWide!!.ratio)
                ) hiddenUltraWide = SeparateLens(id, ratio, physicalOf = mainId)
            }
        } catch (e: Exception) {
            // Physical cameras hidden: fall back to the separate-camera scan below.
        }

        var ultraWide: SeparateLens? = null
        val teles = mutableListOf<SeparateLens>()
        for (info in provider.availableCameraInfos) {
            if (info.lensFacing != CameraSelector.LENS_FACING_BACK) continue
            val id = Camera2CameraInfo.from(info).cameraId
            if (id == mainId) continue
            val ratio = (fovMetric(info) ?: continue) / mainMetric
            when {
                ratio < 0.8f && mainMin >= 0.95f && (ultraWide == null || ratio < ultraWide.ratio) ->
                    ultraWide = SeparateLens(id, ratio)
                ratio > 1.6f && fusedTele.none { abs(ln(it / ratio)) < 0.1f } &&
                    teles.none { abs(ln(it.ratio / ratio)) < 0.1f } -> teles += SeparateLens(id, ratio)
            }
        }
        // A separate ultra-wide listed for apps is preferred; the hidden one is the fallback (Lab).
        if (ultraWide == null) ultraWide = hiddenUltraWide
        separateLenses = listOfNotNull(ultraWide) + teles.sortedBy { it.ratio }
        lensLayoutText = buildString {
            append("main camera $mainId (zoom from ${"%.2f".format(Locale.US, mainMin)}×)")
            val physical = if (android.os.Build.VERSION.SDK_INT < 28) emptySet<String>() else runCatching {
                activity.getSystemService(android.hardware.camera2.CameraManager::class.java)
                    .getCameraCharacteristics(mainId).physicalCameraIds
            }.getOrNull().orEmpty()
            append(if (physical.isEmpty()) " · no physical lenses listed" else " · physical lenses ${physical.joinToString()}")
            val others = provider.availableCameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                .mapNotNull { info ->
                    val id = Camera2CameraInfo.from(info).cameraId
                    if (id == mainId) null else id + (fovMetric(info)?.let { " (%.2f×)".format(Locale.US, it / mainMetric) } ?: "")
                }
            append(if (others.isEmpty()) " · no other back cameras for apps" else " · other back cameras ${others.joinToString()}")
            val clocks = runCatching {
                val manager = activity.getSystemService(android.hardware.camera2.CameraManager::class.java)
                (listOf(mainId) + provider.availableCameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                    .map { Camera2CameraInfo.from(it).cameraId }).distinct().joinToString { id ->
                    val src = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                    "$id " + if (src == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) "realtime" else "uptime"
                }
            }.getOrNull()
            if (clocks != null) append(" · frame clocks $clocks")
            ultraWide?.let { append(" · ultra-wide used: ${it.id}" + if (it.physicalOf != null) " (hidden, inside ${it.physicalOf})" else "") }
            if (BuildConfig.LAB) hiddenCameraIds(mainMetric).takeIf { it.isNotEmpty() }?.let { append(" · hidden camera IDs $it") }
        }
        teleRatios = (fusedTele + teles.map { it.ratio }).map { (it * 10).roundToInt() / 10f }.distinct().sorted()
    }

    /**
     * Lab diagnostics: camera IDs the phone doesn't list for apps but still describes (like SmoothCam's ID list).
     * Only for the report: CameraX can't open these directly; hidden lenses inside a listed camera are used above.
     */
    private var hiddenIdsCache: String? = null
    private fun hiddenCameraIds(mainMetric: Float): String = hiddenIdsCache ?: probeHiddenIds(mainMetric).also { hiddenIdsCache = it }

    private fun probeHiddenIds(mainMetric: Float): String = runCatching {
        val manager = activity.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val listed = manager.cameraIdList.toSet()
        (0 until 64).map { it.toString() }.filter { it !in listed }.mapNotNull { id ->
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return@mapNotNull null
            val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                else -> "other"
            }
            id + " ($facing" + (fovMetric(chars)?.let { " %.2f×".format(Locale.US, it / mainMetric) } ?: "") + ")"
        }.joinToString()
    }.getOrDefault("")

    private fun hasRaw(info: CameraInfo): Boolean {
        val formats = ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats
        return ImageCapture.OUTPUT_FORMAT_RAW in formats || ImageCapture.OUTPUT_FORMAT_RAW_JPEG in formats
    }

    /** The back camera with RAW whose field of view is closest to the main camera's (i.e. the main sensor). */
    private fun findRawCamera(provider: ProcessCameraProvider, main: CameraInfo): String? {
        val mainMetric = fovMetric(main) ?: 1f
        return provider.availableCameraInfos
            .filter { it.lensFacing == CameraSelector.LENS_FACING_BACK && hasRaw(it) }
            .minByOrNull { info -> abs(ln((fovMetric(info) ?: mainMetric) / mainMetric)) }
            ?.let { Camera2CameraInfo.from(it).cameraId }
    }

    private fun fovMetric(info: CameraInfo): Float? {
        val c2 = Camera2CameraInfo.from(info)
        val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            ?: return null
        val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        return if (sensor.width > 0f) focal / sensor.width else null
    }

    private fun fovMetric(chars: CameraCharacteristics): Float? {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        return if (sensor.width > 0f) focal / sensor.width else null
    }

    private fun updateGrades(horizon: Boolean) {
        val isVideo = mode == CaptureMode.VIDEO
        val log = isVideo && videoProfile == VideoProfile.LOG
        val hwLog = log && logHardware
        val hasLut = lutId != null
        processor.previewGrade = when {
            !log -> OutputGrade(look = true, lut = hasLut, horizon = horizon)
            logViewAssist -> OutputGrade(transform = if (hwLog) 1 else 0, look = false, lut = hasLut, horizon = horizon)
            else -> OutputGrade(transform = if (hwLog) 0 else 2, look = false, lut = false, horizon = horizon)
        }
        val bake = lutTarget == LutTarget.ALL && hasLut
        processor.videoGrade = when {
            !log -> OutputGrade(look = true, lut = bake, blurScale = 0.65f, horizon = horizon)
            bake -> OutputGrade(transform = if (hwLog) 1 else 0, look = false, lut = true, blurScale = 0.65f, horizon = horizon)
            else -> OutputGrade(transform = if (hwLog) 0 else 2, look = false, lut = false, blurScale = 0.65f, horizon = horizon)
        }
    }

    // endregion

    // region Zoom

    private fun onZoomFrame(zoom: Float, velocity: Float) {
        if (BuildConfig.LAB) zoomDetents(zoom)
        zoomUi.zoom = zoom
        zoomUi.target = zoomAnimator.targetZoom
        maybeHopLens()
        val base = activeLens?.ratio ?: 1f
        val wanted = if (hardwareAssist) (zoom / base).coerceIn(hardwareMinZoom, max(hardwareMinZoom, hardwareMaxZoom))
        else 1f
        val gpuZoom = effectActive && digitalZoomAllowed
        // Stepped camera zoom + GPU fill (beta.13–15) is off: it removed dropped frames on the Galaxy A36 but made the
        // zoom less elastic. The camera zoom follows the spring on every frame again, as in beta.12.
        val canFill = STEPPED_CAMERA_ZOOM && gpuZoom && processor.appliedZoomReported
        val hardware = hardwareZoomFor(wanted, canFill, settled = abs(zoom - zoomAnimator.targetZoom) < zoom * 0.002f || abs(velocity) < 0.02f, velocity = velocity)
        val digital = if (gpuZoom) max(1f, zoom / (hardware * base)) else 1f
        currentDigitalZoom = digital
        if (!lensHopInProgress && abs(hardware - lastHardwareZoom) > hardware * 0.0005f) {
            camera?.cameraControl?.setZoomRatio(hardware)
            lastHardwareZoom = hardware
            lastHardwareZoomAt = SystemClock.uptimeMillis()
        }
        processor.updateZoom(zoom, velocity, digital, wantedCameraZoom = if (canFill) zoom / base else 0f)
    }

    /**
     * The camera zoom to request for this frame. A new zoom request on every frame (30/s while zooming) makes some
     * cameras (Galaxy A36, tester reports) drop frames in both preview and video. When MegaCam draws the picture
     * itself, the camera zoom moves in ~5% steps at most ~10 times a second, always at or just below the wanted
     * zoom, and the GPU's digital zoom fills the small gap so the motion stays smooth. Zooming out past the
     * current step, and the final resting zoom, are applied at once (the GPU can't zoom out, and the still picture
     * must be fully optical).
     */
    private fun hardwareZoomFor(wanted: Float, canFill: Boolean, settled: Boolean, velocity: Float): Float {
        val last = lastHardwareZoom
        if (!canFill || last <= 0f || settled || lensHopInProgress) return wanted
        fun stepBelow(z: Float) = exp(floor(ln(z) / ZOOM_STEP_LOG) * ZOOM_STEP_LOG).coerceIn(hardwareMinZoom, wanted)
        val sinceLast = SystemClock.uptimeMillis() - lastHardwareZoomAt
        if (velocity < 0f) {
            // Zooming out: the GPU can only zoom in, so the camera must stay wider than the picture. Ask for where
            // the zoom will be once this request has taken effect and the next one is due (camera latency + one
            // interval), so the GPU always has room to fill and the glide keeps its spring.
            val ahead = wanted * 2f.pow(velocity * ZOOM_OUT_LEAD_S)
            return when {
                last > wanted * 1.0005f -> stepBelow(ahead)                           // already too tight: now
                last > ahead && sinceLast >= ZOOM_OUT_REQUEST_INTERVAL_MS -> stepBelow(ahead)
                else -> last
            }
        }
        return if (sinceLast < ZOOM_REQUEST_INTERVAL_MS) last else stepBelow(wanted)
    }

    /** Which camera should serve this zoom: a separate telephoto past its native zoom, the ultra-wide below 1x. */
    private fun lensFor(zoom: Float): SeparateLens? {
        val current = activeLens
        for (tele in separateLenses.filter { it.ratio > 1f }.sortedByDescending { it.ratio }) {
            val threshold = if (current == tele) tele.ratio * 0.97f else tele.ratio   // hysteresis
            if (zoom >= threshold) return tele
        }
        val ultraWide = separateLenses.firstOrNull { it.ratio < 1f } ?: return null
        val threshold = if (current == ultraWide) 1.0f else 0.97f
        return if (zoom < threshold) ultraWide else null
    }

    /**
     * Phones whose ultra-wide / telephoto are separate cameras: hop to the right one as the zoom crosses its
     * native zoom. The jump is hidden behind a blurred freeze-frame that cross-fades into the new lens.
     */
    private fun maybeHopLens() {
        if (separateLenses.isEmpty() || lensHopInProgress || !hardwareAssist) return
        // Lab: switch when the zoom on screen reaches the lens boundary, not when the target is set, so a jump from
        // 20x to 0.6x glides down to 1x on the main camera first (and 0.6x to 20x up to 1x on the ultra-wide).
        val next = lensFor(if (BuildConfig.SMOOTH_LENS_HOP) zoomUi.zoom else zoomAnimator.targetZoom)
        if (next == activeLens) return
        if (isRecording) {
            // Switching camera mid-recording froze the video on CameraX's shared preview/video stream (Galaxy A36,
            // 1.2-beta.7/8): the recorder doesn't reconnect after the rebind. Off until MegaCam encodes the video
            // itself; hopDuringRecording() is kept for that.
            if (BuildConfig.SMOOTH_LENS_HOP) return hopBetweenSegments(next)
            if (!RECORDING_LENS_SWITCH) {
                if (!lensLockNoticeShown) {
                    lensLockNoticeShown = true
                    toast = "Stop recording to switch lens"
                }
                return
            }
            return hopDuringRecording(next)
        }
        lensHopInProgress = true
        freezeZoom = zoomUi.zoom
        freezeFrame = previewView.bitmap
        if (BuildConfig.SMOOTH_LENS_HOP) holdZoomForHop(next)
        activeLens = next
        activity.lifecycleScope.launch {
            bind(keepZoom = true)
            awaitNewLensAtZoom()
            lensHopInProgress = false
            lastHardwareZoom = -1f
            onZoomFrame(zoomUi.zoom, 0f)
            freezeFrame = null
            heldZoomTarget?.let { target -> heldZoomTarget = null; zoomAnimator.animateTo(target) }
        }
    }

    /**
     * Switches lens while recording. The recording is persistent, so it carries on while the same preview and
     * video use cases are rebound to the other camera; the preview shows the blurred freeze-frame meanwhile.
     * If the other lens can't be bound, the previous one is rebound so the recording keeps going.
     */
    private fun hopDuringRecording(next: SeparateLens?) {
        val provider = provider ?: return
        val args = lastSession ?: return
        val previous = activeLens
        val keepZoom = zoomAnimator.targetZoom
        lensHopInProgress = true
        freezeFrame = previewView.bitmap
        activity.lifecycleScope.launch {
            fun selectorFor(lens: SeparateLens?) = if (lens == null) (if (lensFacing == CameraSelector.LENS_FACING_FRONT) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA) else lensSelector(lens)
            fun bindTo(lens: SeparateLens?): Camera? = runCatching {
                val selector = selectorFor(lens)
                bindSession(
                    provider, selector, provider.getCameraInfo(selector), args.useCases, args.effectTargets,
                    args.wantFps, args.forceRange, args.camera2Fps60, args.measuredBelow60,
                )
            }.getOrNull()
            activeLens = next
            var camera = bindTo(next)
            if (camera == null) {
                Log.w("Zoomify", "Lens switch during recording failed; staying on the previous lens")
                activeLens = previous
                camera = bindTo(previous)
                toast = "This lens can't be switched to while recording"
            }
            if (camera != null) {
                recordingLenses += "camera " + (activeLens?.id ?: "main")
                onCameraBound(camera, keepZoom = true, previousZoom = keepZoom)
                val startFrames = processor.previewFrames
                val started = SystemClock.elapsedRealtime()
                while (processor.previewFrames < startFrames + 2 && SystemClock.elapsedRealtime() - started < 1500) delay(16)
            }
            lensHopInProgress = false
            lastHardwareZoom = -1f
            onZoomFrame(zoomUi.zoom, 0f)
            freezeFrame = null
        }
    }

    /** Velora: presets, the dial and the keyboard all just set the target; the spring does the rest. */
    fun setZoom(value: Float) {
        // While a Lab zoom-out hop holds the zoom, remember the latest wish and apply it once the new lens is live.
        if (heldZoomTarget != null) heldZoomTarget = value else zoomAnimator.animateTo(value)
    }

    /**
     * Lab: while the other lens starts, the zoom holds at the switch point and resumes on the new lens. Zooming out
     * it always holds (a frozen frame can't show a wider view, so it would shrink). Zooming in it holds only for a
     * long jump (e.g. a tap from 0.6x to 20x), where following the target would stretch the frozen frame; a normal
     * drag keeps following it, which looks continuous.
     */
    private fun holdZoomForHop(next: SeparateLens?) {
        val target = zoomAnimator.targetZoom
        val wider = (next?.ratio ?: 1f) < (activeLens?.ratio ?: 1f)
        when {
            wider -> {
                heldZoomTarget = target
                zoomAnimator.snapTo(min(zoomUi.zoom, ULTRA_WIDE_HOLD_ZOOM))
            }
            target > zoomUi.zoom * 1.25f -> {
                heldZoomTarget = target
                zoomAnimator.snapTo(max(zoomUi.zoom, 1f))
            }
        }
    }

    /**
     * After a lens hop's rebind: ask the new camera for the zoom on screen right away and keep the freeze-frame up
     * until its frames really come at that zoom. Before, the first frames came at the lens's own native zoom (the
     * whole 0.6x picture), so the view flashed out to 0.6x and back before gliding.
     */
    private suspend fun awaitNewLensAtZoom() {
        val base = activeLens?.ratio ?: 1f
        val wanted = if (hardwareAssist) (zoomUi.zoom / base).coerceIn(hardwareMinZoom, max(hardwareMinZoom, hardwareMaxZoom)) else 1f
        resultZoomRatio = null
        camera?.cameraControl?.setZoomRatio(wanted)
        lastHardwareZoom = wanted
        lastHardwareZoomAt = SystemClock.uptimeMillis()
        val startFrames = processor.previewFrames
        val started = SystemClock.elapsedRealtime()
        fun zoomApplied() = resultZoomRatio?.let { abs(it - wanted) < wanted * 0.03f } ?: false
        while ((processor.previewFrames < startFrames + 2 || !zoomApplied()) &&
            SystemClock.elapsedRealtime() - started < 1500) delay(16)
        // The preview lags the capture results by a frame or two.
        val applied = processor.previewFrames
        while (processor.previewFrames < applied + 2 && SystemClock.elapsedRealtime() - started < 1700) delay(16)
    }

    /** Lab: the zoom target to resume once a hop to a wider lens has finished (the zoom holds meanwhile). */
    private var heldZoomTarget: Float? = null

    fun selectPreset(value: Float) {
        setZoom(value)
        buzz(7)
    }

    fun pinchBegan() {
        pinchStartZoom = zoomAnimator.targetZoom
    }

    /** Velora's pinch: start zoom x (finger distance ratio)^1.4. */
    fun pinchChanged(distanceRatio: Float) = setZoom(pinchStartZoom * Math.pow(distanceRatio.toDouble(), 1.4).toFloat())

    /** Velora's double tap: toggles between 1x and 2x. */
    fun doubleTap() {
        setZoom(if (zoomAnimator.targetZoom < 1.6f) 2f else 1f)
        buzz(7)
    }

    // endregion

    // region Settings

    fun switchMode(newMode: CaptureMode) {
        if (isRecording) return run { toast = "Stop recording first" }
        if (newMode == mode) return
        mode = newMode
        saveSettings()
        bind(keepZoom = true)
    }

    fun flipCamera() {
        if (isRecording) return run { toast = "Stop recording before switching cameras" }
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT
        else CameraSelector.LENS_FACING_BACK
        activeLens = null
        torchOn = false
        saveSettings()
        bind(keepZoom = false)
    }

    fun cycleTimer() {
        timerSeconds = when (timerSeconds) { 0 -> 3; 3 -> 10; else -> 0 }
        toast = if (timerSeconds == 0) "Photo timer off" else "$timerSeconds-second photo timer"
        saveSettings()
    }

    /** Lab PORTRAIT tab: lens blur behind people, in PHOTO and VIDEO. */
    fun togglePortrait() {
        if (mode == CaptureMode.LIVE) { toast = "Portrait works in PHOTO and VIDEO"; return }
        if (isRecording) return
        portraitOn = !portraitOn
        if (portraitOn && liveSegmenter == null) liveSegmenter = SegmenterFactory.create(activity, stream = true)
        if (portraitOn && liveSegmenter == null) {
            portraitOn = false
            toast = "Portrait needs MegaCam Lab"
            return
        }
        applyPortrait()
        // Video needs the recording routed through the GPU (rebind); photo only changes the preview.
        if (mode == CaptureMode.VIDEO) bind(keepZoom = true)
        toast = if (portraitOn) "Portrait on · Auto keeps the subject sharp" else "Portrait off"
    }

    fun choosePortraitAuto(auto: Boolean) { portraitAuto = auto; applyPortrait() }
    fun choosePortraitFocus(value: Float) { portraitFocus = value.coerceIn(0f, 1f); applyPortrait() }
    fun choosePortraitStrength(value: Float) { portraitStrength = value.coerceIn(0f, 1f); applyPortrait() }
    /** Share of the picture the segmenter sees as people (0 = nobody), for the hint under the sliders. */
    fun portraitSubjectShare(): Float = processor.portraitSubject
    /** The blur strength as a lens aperture, f/16 (none) ... f/1.4 (strongest). */
    fun portraitAperture(): String = "f/%.1f".format(Locale.US, 16.0 * Math.pow(1.4 / 16.0, portraitStrength.toDouble()))

    private fun applyPortrait() {
        processor.segmenter = liveSegmenter
        processor.portraitOn = BuildConfig.LAB && portraitOn && mode != CaptureMode.LIVE
        processor.portraitAuto = portraitAuto
        processor.portraitFocus = portraitFocus
        processor.portraitStrength = portraitStrength
    }

    /** Lab HORIZON tab: video uses stabilization's horizon lock, photo and live use the levelled crop. */
    fun toggleHorizon() {
        if (mode == CaptureMode.VIDEO) {
            if (isRecording) return
            chooseStabilization(if (stabilization == Stabilization.HORIZON_LOCK) Stabilization.STANDARD else Stabilization.HORIZON_LOCK)
            toast = if (stabilization == Stabilization.HORIZON_LOCK) "Horizon lock on for video" else "Horizon lock off for video"
        } else togglePhotoHorizonLock()
    }
    val horizonOn: Boolean get() = if (mode == CaptureMode.VIDEO) stabilization == Stabilization.HORIZON_LOCK else photoHorizonLock

    fun togglePhotoHorizonLock() {
        photoHorizonLock = !photoHorizonLock
        saveSettings()
        if (!isRecording) bind(keepZoom = true)
        toast = if (photoHorizonLock) "Horizon lock on for photos" else "Horizon lock off for photos"
    }

    fun toggleWatermark() {
        watermarkOn = !watermarkOn
        saveSettings()
        toast = if (watermarkOn) "Info pill on · shown in videos" else "Info pill off"
    }

    /** Where the pill goes: upright for a portrait recording, along a side edge when the phone is held landscape. */
    // The video buffer stays in the sensor's orientation and the file carries a rotation tag, so the pill is drawn
    // turned by that same rotation: it then reads upright at the bottom of the picture as it's played back.
    private fun watermarkRotationNow(): Int {
        val device = when (targetRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val front = lensFacing == CameraSelector.LENS_FACING_FRONT
        val r = if (front) (sensorOrientationDeg + device) % 360 else (sensorOrientationDeg - device + 360) % 360
        return when (r) { 90 -> 1; 180 -> 2; 270 -> -1; else -> 0 }
    }

    /** The pill's text for this recording: phone name, the resolution really recorded, frame rate, MegaCam. */
    private fun watermarkTextNow(): String? {
        if (!BuildConfig.LAB || !watermarkOn) return null
        val device = if (android.os.Build.VERSION.SDK_INT < 25) null else runCatching {
            android.provider.Settings.Global.getString(activity.contentResolver, android.provider.Settings.Global.DEVICE_NAME)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
        val size = videoCapture?.resolutionInfo?.resolution
        val long = size?.let { max(it.width, it.height) } ?: 0
        val res = when {
            long >= 3800 -> "4K"
            long >= 1900 -> "1080p"
            long >= 1200 -> "720p"
            else -> videoResolution.label
        }
        return "$device · $res · $activeFps fps · MegaCam"
    }

    fun toggleGrid() {
        gridOn = !gridOn
        saveSettings()
    }

    fun toggleTorch() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) return run { toast = "Torch not supported by this camera" }
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
    }

    fun updateBlurStrength(value: Float) {
        blurStrength = value
        processor.blurStrength = value
    }

    fun updateSmoothness(value: Float) {
        smoothness = value
        zoomAnimator.smoothness = value.toDouble()
    }

    fun updateExposure(value: Float) {
        exposureEv = (value * 10).roundToInt() / 10f
        applyExposure()
    }

    private fun applyExposure() {
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        val step = state.exposureCompensationStep.toFloat()
        if (step <= 0f) return
        // Log is recorded 1 EV under to protect highlights (the Log -> Rec709 conversion brings it back).
        val offset = if (mode == CaptureMode.VIDEO && videoProfile == VideoProfile.LOG) ZoomifyLog.EXPOSURE_OFFSET_EV else 0f
        val index = ((exposureEv + offset) / step).roundToInt()
            .coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
        cam.cameraControl.setExposureCompensationIndex(index)
    }

    private inline fun changeAndRebind(block: () -> Unit) {
        if (isRecording) return run { toast = "Stop recording first" }
        block()
        saveSettings()
        bind(keepZoom = true)
    }

    fun chooseResolution(value: VideoResolution) = changeAndRebind { videoResolution = value }
    fun chooseBitrate(value: VideoBitrate) = changeAndRebind { bitrate = value }
    fun chooseFrameRate(value: Int) = changeAndRebind { frameRate = value }
    fun chooseVideoPath(value: VideoPath) = changeAndRebind { videoPath = value }
    fun choosePhotoFormat(value: PhotoFormat) = changeAndRebind { photoFormat = value }
    fun choosePreviewPerformance(value: PreviewPerformance) = changeAndRebind { previewPerformance = value }
    fun chooseSharpening(value: Sharpening) = changeAndRebind { sharpening = value }
    fun chooseStabilization(value: Stabilization) {
        changeAndRebind {
            stabilization = value
            if (value == Stabilization.HORIZON_LOCK && !horizonLock.available) toast = "No motion sensor for horizon lock"
        }
        // Horizon lock crops ~2× to stay level at any angle; like Samsung, start on the ultra-wide so the view
        // stays close to the normal 1× field of view.
        if (value == Stabilization.HORIZON_LOCK && !isRecording && mode == CaptureMode.VIDEO &&
            lensFacing == CameraSelector.LENS_FACING_BACK && zoomUi.minZoom < 0.95f && zoomAnimator.targetZoom >= 0.95f
        ) {
            setZoom(zoomUi.minZoom)
            toast = "Horizon lock on · ultra-wide for a ~1× view"
        }
    }
    fun chooseVideoProfile(value: VideoProfile) = changeAndRebind {
        videoProfile = value
        if (value == VideoProfile.HDR && !hdrSupported) toast = "10-bit HDR isn't supported by this camera"
        if (value == VideoProfile.LOG && !logHardware) toast = "Log is emulated on this phone (no custom tone curve)"
    }

    fun toggleMirror() = changeAndRebind { mirrorFront = !mirrorFront }

    fun toggleGyroStabilizer() = changeAndRebind { gyroStabilizer = !gyroStabilizer }

    fun copyDiagnostics() {
        val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("MegaCam diagnostics", fpsDiagnostics))
        toast = "Diagnostics copied"
    }

    private val versionName: String by lazy {
        runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }.getOrNull() ?: "?"
    }

    private fun buildFpsDiagnostics(capture: Int, preview: Int, size: Size?): String {
        val ae = resultAeRange?.let { "${it.lower}-${it.upper}" } ?: "not reported"
        val frameMs = if (resultFrameDurationNs > 0) "%.1f ms".format(Locale.US, resultFrameDurationNs / 1e6) else "?"
        val expMs = if (resultExposureNs > 0) "%.1f ms".format(Locale.US, resultExposureNs / 1e6) else "?"
        fun named(v: Int?, names: List<String>) = v?.let { names.getOrNull(it) ?: "$it" } ?: "not reported"
        return buildString {
            appendLine("MegaCam ${versionName} · ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE}")
            appendLine("Mode: ${mode.name} ${videoResolution.label} ${frameRate} fps selected · path ${effectivePath.label} · stabilisation ${stabilization.label}")
            appendLine("60 fps: ${if (fps60Supported) "offered" else "not offered"} · $fps60Reason")
            appendLine("Requested AE range: $requestedAeText · camera used: $ae")
            appendLine("CameraX ranges for this session: $cameraxRangesText")
            appendLine("Capture (camera) rate: $capture fps · frame duration $frameMs · exposure $expMs")
            appendLine("Preview drawn: ${if (effectActive) "$preview fps" else "direct (not drawn by MegaCam)"}")
            appendLine("Streams: camera→GPU ${processor.inputWidth}×${processor.inputHeight} · output ${size?.let { "${it.width}×${it.height}" } ?: "?"}")
            appendLine("EIS: ${named(resultEis, listOf("off", "on", "preview"))} · OIS: ${named(resultOis, listOf("off", "on"))}" +
                " · horizon engine: ${if (processor.stabilizer != null) "gyro 3-axis" else if (horizonActive) "level lock" else "off"}")
            appendLine("Lenses: $lensLayoutText")
            appendLine("Video sizes offered: $videoQualitiesText")
            camera?.let { appendLine("4K facts: ${video4kFacts(Camera2CameraInfo.from(it.cameraInfo).cameraId)}") }
            if (BuildConfig.LAB) appendLine("4K retry (Lab): $videoSizeRetryText")
            appendLine("Motion blur samples: ${processor.blurTaps}/8 (adapts to GPU load; 4K recording uses ${processor.bigRecordingTaps})")
            appendLine("Video frames drawn: ${processor.videoFrames} · clock jump at last lens switch: ${processor.lastVideoClockJumpMs?.let { "$it ms (corrected)" } ?: "none"}")
            appendLine("Lens now: ${lastPhysicalCameraId ?: "not reported"} · zoom ${resultZoomRatio?.let { "%.2f×".format(Locale.US, it) } ?: "?"} · lenses used in last recording: $lastRecordingLenses")
            append("Last recording: ${lastRecordingFps.ifEmpty { "none yet" }}")
        }
    }

    private fun configureGyroStabilizer(c2: Camera2CameraInfo) {
        val orientation = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val active = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val pixelArray = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val physical = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val intrinsics = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        val activeWidth = active?.width() ?: 4000
        val fPx = when {
            intrinsics != null && intrinsics[0] > 0f -> intrinsics[0].toDouble()
            focal != null && physical != null && pixelArray != null && physical.width > 0f ->
                focal.toDouble() * pixelArray.width / physical.width
            else -> activeWidth * 0.8   // ~64° horizontal field of view as a last resort
        }
        gyroStab.sensorOrientation = orientation
        gyroStab.activeWidth = activeWidth
        gyroStab.activeHeight = active?.height() ?: 3000
        gyroStab.focalActivePx = fPx
        gyroStab.cameraClockIsRealtime = horizonLock.cameraClockIsRealtime
        Log.i("Zoomify", "Gyro stabiliser: sensor $orientation°, active ${activeWidth}x${active?.height()}, f=${"%.0f".format(Locale.US, fPx)} px")
    }

    fun chooseLook(value: ColorLook) {
        colorLook = value
        processor.look = value
    }

    fun chooseLut(id: String?) {
        lutId = id
        if (id == null) processor.setLut(null) else loadLutInBackground(id)
        updateGrades(processor.previewGrade.horizon)
    }

    /** Reads a LUT off the main thread (it's ~1 MB of text), then hands it to the GPU if it's still the chosen one. */
    private fun loadLutInBackground(id: String) {
        LutLibrary.cached(id)?.let { processor.setLut(it); return }
        ioExecutor.execute {
            val lut = LutLibrary.load(activity, id)
            mainExecutor.execute { if (lutId == id) processor.setLut(lut) }
        }
    }

    fun chooseLutTarget(value: LutTarget) {
        lutTarget = value
        updateGrades(processor.previewGrade.horizon)
    }

    fun toggleLogViewAssist() {
        logViewAssist = !logViewAssist
        updateGrades(processor.previewGrade.horizon)
    }

    fun exportLogLut() {
        ioExecutor.execute {
            val ok = LutLibrary.exportToDownloads(activity, LutLibrary.LOG_LUT_ID)
            mainExecutor.execute {
                toast = if (ok) "Saved ${LutLibrary.LOG_LUT_ID}.cube to Downloads/MegaCam" else "Couldn't save the LUT"
            }
        }
    }

    fun choosePhotoPipeline(value: PhotoPipeline) {
        photoPipeline = value
        saveSettings()
    }

    fun toggleHardwareAssist() {
        hardwareAssist = !hardwareAssist
        if (!hardwareAssist) {
            if (activeLens != null) {
                activeLens = null
                bind(keepZoom = false)
            }
            camera?.cameraControl?.setZoomRatio(1f)
            lastHardwareZoom = 1f
        }
        updateZoomRange(hardwareMinZoom, hardwareMaxZoom)
        zoomAnimator.animateTo(zoomAnimator.targetZoom)
        toast = if (hardwareAssist) "Hardware zoom on · lenses switch automatically" else "Smooth digital zoom on"
    }

    fun toggleMic() {
        micEnabled = !micEnabled
        saveSettings()
    }

    // endregion

    // region Focus

    fun focus(offset: Offset) {
        val camera = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(offset.x, offset.y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        camera.cameraControl.startFocusAndMetering(action)
        focusPoint = offset
        focusJob?.cancel()
        focusJob = activity.lifecycleScope.launch {
            delay(750)
            focusPoint = null
        }
    }

    // endregion

    // region Capture

    fun shutter() {
        when (mode) {
            CaptureMode.PHOTO -> takePhoto()
            CaptureMode.LIVE -> takeLivePhoto()
            CaptureMode.VIDEO -> if (isRecording) stopRecording() else startRecording()
        }
    }

    /** Lab: a light haptic tick as the zoom passes each preset (0.6x, 1x, 2x, 5x…), like detents on a lens ring. */
    private var detentZoom = 0f
    private fun zoomDetents(zoom: Float) {
        val previous = detentZoom
        detentZoom = zoom
        if (previous <= 0f) return
        val lo = min(previous, zoom); val hi = max(previous, zoom)
        if (zoomUi.presets.any { it > lo && it <= hi }) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                } else buzz(8)
            } catch (e: Exception) { }
        }
    }

    private fun buzz(ms: Long) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                vibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION") vibrator?.vibrate(ms)
            }
        } catch (e: Exception) {
            // Haptics are optional.
        }
    }

    private fun newName(prefix: String): String =
        prefix + SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss", Locale.US).format(Date())

    private fun takePhoto() {
        if (photoBusy || imageCapture == null) return
        photoBusy = true
        activity.lifecycleScope.launch {
            for (n in timerSeconds downTo 1) {
                countdown = n
                delay(1000)
            }
            countdown = null
            captureNow()
        }
    }

    private fun captureNow() {
        val capture = imageCapture ?: run { photoBusy = false; return }
        flashWhite = true
        activity.lifecycleScope.launch { delay(110); flashWhite = false }
        buzz(20)
        val name = newName("MegaCam_Photo_")
        val digital = currentDigitalZoom
        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = lensFacing == CameraSelector.LENS_FACING_FRONT && mirrorFront
        }
        // Loaded on the save thread below (never here on the main thread); usually already cached by the preview.
        val photoLutId = if (lutTarget == LutTarget.ALL) lutId else null
        val look = if (photoPipeline == PhotoPipeline.PROCESSED) colorLook else ColorLook.NEUTRAL
        // Horizon lock (Lab, photo/live): the counter-rotation the viewfinder shows right now.
        val level = if (horizonActive && mode != CaptureMode.VIDEO) {
            horizonLock.angleAt(SystemClock.elapsedRealtimeNanos()) *
                (if (lensFacing == CameraSelector.LENS_FACING_FRONT) -1f else 1f)
        } else 0f

        fun saved(callback: (ImageCapture.OutputFileResults) -> Unit) = object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) = callback(outputFileResults)
            override fun onError(exception: ImageCaptureException) = finishCapture(null, "Could not save photo: ${exception.message}")
        }

        when (photoFormat) {
            PhotoFormat.RAW -> {
                val remaining = AtomicInteger(2)
                val raw = MediaStoreHelper.imageOutputOptions(activity, name, "image/x-adobe-dng", metadata)
                val jpeg = MediaStoreHelper.imageOutputOptions(activity, name, "image/jpeg", metadata)
                capture.takePicture(raw, jpeg, ioExecutor, saved { results ->
                    if (remaining.decrementAndGet() == 0) finishCapture(results.savedUri, "Saved RAW 16-bit DNG + JPEG")
                })
            }
            PhotoFormat.RAW_ONLY -> {
                val raw = MediaStoreHelper.imageOutputOptions(activity, name, "image/x-adobe-dng", metadata)
                capture.takePicture(raw, ioExecutor, saved { finishCapture(it.savedUri, "Saved RAW 16-bit DNG") })
            }
            PhotoFormat.JPEG -> if (digital > 1.01f || look != ColorLook.NEUTRAL || photoLutId != null || level != 0f || BuildConfig.LAB) {
                // Full-resolution camera JPEG, then Velora's colour + digital zoom on the CPU at full resolution.
                val file = File(activity.cacheDir, "$name.jpg")
                val options = ImageCapture.OutputFileOptions.Builder(file).setMetadata(metadata).build()
                val portraitSettings = if (BuildConfig.LAB && portraitOn && mode == CaptureMode.PHOTO) {
                    PortraitSettings(portraitAuto, portraitFocus, portraitStrength)
                } else null
                val aiModel = aiZoom.modelFor(digital)
                capture.takePicture(options, ioExecutor, saved {
                    val lut = photoLutId?.let { LutLibrary.load(activity, it) }
                    val result = try {
                        MediaStoreHelper.saveProcessedJpeg(activity, file, digital, look, lut, name,
                            levelRadians = level, cleanColourNoise = BuildConfig.LAB, keepCropResolution = BuildConfig.LAB,
                            portrait = portraitSettings)
                    } catch (e: Throwable) {
                        null
                    }
                    if (result != null) {
                        finishCapture(result.first,
                            "Saved high-quality JPEG · ${result.second}" + if (aiModel != null) " · AI enhancing a copy…" else "")
                    } else {
                        finishCapture(null, "Could not process the photo")
                    }
                    if (aiModel != null && result != null) {
                        // The original is saved; the enhanced copy follows on its own thread.
                        aiExecutor.execute { saveAiCopy(file, digital, look, lut, name, level, portraitSettings, aiModel) }
                    } else {
                        file.delete()
                    }
                })
            } else {
                val options = MediaStoreHelper.imageOutputOptions(activity, name, "image/jpeg", metadata)
                capture.takePicture(options, ioExecutor, saved { finishCapture(it.savedUri, "Saved high-quality JPEG · sensor") })
            }
            else -> {
                val options = MediaStoreHelper.imageOutputOptions(activity, name, "image/jpeg", metadata)
                capture.takePicture(options, ioExecutor, saved { finishCapture(it.savedUri, "Saved ${photoFormat.label} photo") })
            }
        }
    }

    /** Lab AI Zoom Enhance: saves an enhanced copy ("_AI") next to the original, or explains why it didn't. */
    private fun saveAiCopy(
        file: File, digital: Float, look: ColorLook, lut: Lut?, name: String, level: Float,
        portrait: PortraitSettings?, modelId: String,
    ) {
        val engine = aiZoom.engine
        var message = "AI enhance failed"
        try {
            val result = if (engine == null) null else MediaStoreHelper.saveProcessedJpeg(
                activity, file, digital, look, lut, "${name}_AI",
                levelRadians = level, cleanColourNoise = true, keepCropResolution = true, portrait = portrait,
                enhance = { crop, fullW, fullH ->
                    val r = engine.enhance(crop, modelId, fullW, fullH)
                    message = r.message
                    r.bitmap
                },
            )
            if (result != null) {
                val thumb = MediaStoreHelper.loadThumbnail(activity, result.first)
                mainExecutor.execute {
                    lastCapture = LastCapture(result.first, isVideo = false)
                    if (thumb != null) thumbnail = thumb
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("Zoomify", "AI enhance failed", t)
            message = if (t is OutOfMemoryError) "AI enhance: not enough memory, try a lighter model" else "AI enhance failed"
        } finally {
            file.delete()
        }
        mainExecutor.execute {
            toast = message
            aiZoom.lastResult = message
        }
    }

    /** Called on the IO thread. */
    private fun finishCapture(uri: Uri?, message: String?) {
        livePhotoSaved?.let { listener -> livePhotoSaved = null; listener(uri) }
        val bitmap = uri?.let { MediaStoreHelper.loadThumbnail(activity, it) }
        mainExecutor.execute {
            photoBusy = false
            if (uri != null) lastCapture = LastCapture(uri, isVideo = false)
            if (bitmap != null) thumbnail = bitmap
            if (message != null) toast = message
        }
    }

    @SuppressLint("MissingPermission")
    @kotlin.OptIn(androidx.camera.video.ExperimentalPersistentRecording::class)
    private fun startRecording() {
        if (BuildConfig.SMOOTH_LENS_HOP) return startSegmentedRecording()
        val capture = videoCapture ?: return
        if (recording != null) return   // a second tap while the first recording is still starting
        horizonLock.targetRotation = targetRotation
        val pending = capture.output.prepareRecording(activity, MediaStoreHelper.videoOutputOptions(activity, newName("MegaCam_")))
        val hasMic = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        // A persistent recording (survives a camera rebind) is only needed for mid-recording lens switching.
        val base = if (RECORDING_LENS_SWITCH) pending.asPersistentRecording() else pending
        val withAudio = if (micEnabled && hasMic) base.withAudioEnabled() else base
        if (micEnabled && !hasMic) toast = "Mic permission unavailable · silent recording"
        processor.resetVideoClock()
        lensLockNoticeShown = false
        recordingLenses.clear()
        recordingLenses += "camera " + (activeLens?.id ?: "main")
        processor.watermarkRotation = watermarkRotationNow()
        processor.watermarkText = watermarkTextNow()
        isRecording = true
        recordingStartedAt = SystemClock.elapsedRealtime()
        buzz(25)
        val size = capture.resolutionInfo?.resolution
        val sizeText = if (size != null) "${size.width}×${size.height}" else videoResolution.label
        toast = "${effectivePath.label} recording · $sizeText · $activeFps fps · ${bitrate.mbps} Mb/s target"
        recording = try {
            withAudio.start(mainExecutor) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> recordingStartedAt = SystemClock.elapsedRealtime()
                    is VideoRecordEvent.Finalize -> {
                        isRecording = false
                        recording = null
                        val uri = event.outputResults.outputUri
                        if (uri != Uri.EMPTY) {
                            ioExecutor.execute {
                                val bitmap = MediaStoreHelper.loadThumbnail(activity, uri)
                                val recorded = MediaStoreHelper.recordedFrameRate(activity, uri)
                                mainExecutor.execute {
                                    lastCapture = LastCapture(uri, isVideo = true)
                                    if (bitmap != null) thumbnail = bitmap
                                    lastRecordingFps = recorded?.let { "%.1f fps (%d frames)".format(Locale.US, it.first, it.second) } ?: "unknown"
                                    toast = "Video saved $sizeText · MP4" + (recorded?.let { " · %.1f fps recorded".format(Locale.US, it.first) } ?: "")
                                }
                            }
                        } else if (event.hasError()) {
                            toast = "Recording failed (error ${event.error})"
                        }
                    }
                }
            }
        } catch (e: IllegalStateException) {
            // CameraX refuses to start (camera still rebinding, or a recording already active): don't crash.
            android.util.Log.w("Zoomify", "Recording could not start", e)
            isRecording = false
            toast = "Camera not ready, tap record again"
            null
        }
    }

    private fun stopRecording() {
        processor.watermarkText = null
        if (BuildConfig.SMOOTH_LENS_HOP && segmentRecording) {
            stopSegmentedRecording()
            return
        }
        lastRecordingLenses = synchronized(recordingLenses) {
            if (recordingLenses.isEmpty()) "not reported by this phone" else recordingLenses.joinToString(" → ")
        }
        recording?.stop()
        recording = null
        isRecording = false
        buzz(20)
    }

    // region MegaCam Lab: recording in segments so the lens can change mid-recording

    /*
     * CameraX's recorder doesn't survive the camera being swapped mid-recording on phones like the Galaxy A36
     * (separate ultra-wide camera): the video froze. Lab records one segment per lens instead: at a lens switch the
     * current segment is finished, the other camera is bound (starting at the same framing, as in preview) and a new
     * segment starts. On stop, the segments are joined into one MP4 without re-encoding. Each switch drops the
     * ~0.5–1 s it takes to stop, rebind and restart; the joined video cuts straight from one lens to the other.
     */
    private var segmentRecording = false
    private var segmentSwitch = false
    private var segmentHopTarget: SeparateLens? = null
    private var segmentHopPending = false
    private val segmentFiles = mutableListOf<File>()
    private var segmentName = ""
    /** Uncut sound: one microphone recording for the whole video, and when each video segment really started. */
    private var labAudio: LabAudioRecorder? = null
    private val segmentStarts = mutableListOf<Long>()
    /** Stop was pressed; the running (or about-to-start) segment ends once it's long enough to keep. */
    private var segmentStopRequested = false
    /** Between two segments: the old one is finalised and the next lens is being bound. */
    private var segmentGap = false
    @Volatile private var segmentRecordedNs = 0L

    /** Stops the running segment once it has at least MIN_SEGMENT_NS of video (or after 2.5 s regardless). */
    private suspend fun awaitSegmentLongEnough() {
        val started = SystemClock.elapsedRealtime()
        while (segmentRecordedNs < MIN_SEGMENT_NS && SystemClock.elapsedRealtime() - started < 2500) delay(30)
    }

    private fun startSegmentedRecording() {
        if (videoCapture == null || segmentRecording) return   // the last one is still finishing its tail
        segmentStopRequested = false
        segmentGap = false
        horizonLock.targetRotation = targetRotation
        segmentFiles.forEach { it.delete() }
        segmentFiles.clear()
        segmentName = newName("MegaCam_")
        segmentRecording = true
        processor.resetVideoClock()
        recordingLenses.clear()
        recordingLenses += "camera " + (activeLens?.id ?: "main")
        isRecording = true
        recordingStartedAt = SystemClock.elapsedRealtime()
        buzz(25)
        toast = "Lab recording · lens switching on"
        processor.watermarkRotation = watermarkRotationNow()
        processor.watermarkText = watermarkTextNow()
        segmentStarts.clear()
        val hasMic = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        labAudio = if (UNCUT_SOUND && micEnabled && hasMic) {
            LabAudioRecorder(File(activity.cacheDir, "lab_audio.m4a").also { it.delete() }).also { it.start() }
        } else null
        startSegment()
    }

    private fun startSegment() {
        val capture = videoCapture ?: return finishSegmentedRecording()
        val file = File(activity.cacheDir, "lab_segment_${segmentFiles.size}.mp4").also { it.delete() }
        segmentFiles += file
        val hasMic = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val pending = capture.output.prepareRecording(activity, FileOutputOptions.Builder(file).build())
        // The sound comes from LabAudioRecorder for the whole video; segments carry picture only.
        val withAudio = if (labAudio == null && micEnabled && hasMic) pending.withAudioEnabled() else pending
        val slot = segmentStarts.size
        segmentStarts += 0L
        segmentRecordedNs = 0L
        segmentGap = false
        recording = withAudio.start(mainExecutor) { event ->
            if (event is VideoRecordEvent.Start) {
                activity.lifecycleScope.launch { delay(CUT_BLUR_HOLD_MS); processor.cutBlur = 0f }
            }
            // When this segment started, on the System.nanoTime clock: "now minus what's been recorded so far".
            // Event delivery can only make that later, so the earliest estimate is the most accurate.
            val recorded = event.recordingStats.recordedDurationNanos
            if (event !is VideoRecordEvent.Finalize) segmentRecordedNs = recorded
            if (recorded > 0) {
                val estimate = System.nanoTime() - recorded
                if (segmentStarts[slot] == 0L || estimate < segmentStarts[slot]) segmentStarts[slot] = estimate
            }
            if (event !is VideoRecordEvent.Finalize) return@start
            recording = null
            if (segmentHopPending && !segmentStopRequested) continueAfterSegment() else finishSegmentedRecording()
        }
        // Stop was pressed while switching lens: the new lens still gets its short piece, as seen on screen.
        if (segmentStopRequested) activity.lifecycleScope.launch { awaitSegmentLongEnough(); recording?.stop() }
    }

    /** Zoom crossed a lens while recording: end this segment; the switch happens when it's finalised. */
    private fun hopBetweenSegments(next: SeparateLens?) {
        if (segmentHopPending || recording == null) return
        lensHopInProgress = true
        holdZoomForHop(next)
        segmentHopTarget = next
        segmentHopPending = true
        // A quick full-frame blur into the cut (and out of it once the next segment starts).
        activity.lifecycleScope.launch {
            // A segment cut too early (just after Record, or just after the last switch) can come out empty.
            awaitSegmentLongEnough()
            if (segmentStopRequested || !segmentRecording) return@launch
            freezeZoom = zoomUi.zoom
            freezeFrame = previewView.bitmap
            processor.cutBlur = 1f
            delay(CUT_BLUR_IN_MS)
            recording?.stop()
        }
    }

    private fun continueAfterSegment() {
        segmentHopPending = false
        segmentGap = true
        activeLens = segmentHopTarget
        segmentSwitch = true
        try { bind(keepZoom = true) } finally { segmentSwitch = false }
        recordingLenses += "camera " + (activeLens?.id ?: "main")
        activity.lifecycleScope.launch {
            awaitNewLensAtZoom()
            lensHopInProgress = false
            lastHardwareZoom = -1f
            onZoomFrame(zoomUi.zoom, 0f)
            freezeFrame = null
            heldZoomTarget?.let { target -> heldZoomTarget = null; zoomAnimator.animateTo(target) }
            if (segmentRecording) startSegment() else finishSegmentedRecording()
        }
    }

    private fun stopSegmentedRecording() {
        lastRecordingLenses = synchronized(recordingLenses) { recordingLenses.joinToString(" → ") }
        isRecording = false
        buzz(20)
        // Finishing happens when the last segment is finalised. A segment that has only just started (right after
        // Record or a lens switch) records up to a second more first, so nothing seen on screen is lost.
        segmentStopRequested = true
        when {
            recording != null -> activity.lifecycleScope.launch { awaitSegmentLongEnough(); recording?.stop() }
            segmentGap -> Unit   // continueAfterSegment starts the next segment, which then stops itself
            !segmentHopPending -> finishSegmentedRecording()
        }
    }

    /** Joins the segments into one video in the gallery (or saves them separately if they can't be joined). */
    private fun finishSegmentedRecording() {
        processor.cutBlur = 0f
        if (!segmentRecording) return
        segmentRecording = false
        isRecording = false
        processor.watermarkText = null
        if (lensHopInProgress) {
            // Stopped in the middle of a lens switch: stay on the current lens and release the held picture.
            lensHopInProgress = false
            freezeFrame = null
            heldZoomTarget?.let { target -> heldZoomTarget = null; zoomAnimator.animateTo(target) }
        }
        val files = segmentFiles.toList()
        segmentFiles.clear()
        val starts = segmentStarts.toList()
        val audio = labAudio
        labAudio = null
        val name = segmentName
        toast = if (files.size > 1) "Joining ${files.size} lens segments…" else "Saving video…"
        ioExecutor.execute {
            var uri: Uri? = null
            if (audio != null) {
                audio.stop()
                val audioFile = File(activity.cacheDir, "lab_audio.m4a")
                if (audio.ok) {
                    uri = MediaStoreHelper.saveRealTimeVideo(
                        activity, files.mapIndexed { i, f -> f to (starts.getOrNull(i) ?: 0L) }, audioFile, audio.startNanos, name,
                    )
                }
                if (uri == null) Log.w("Zoomify", "Uncut-sound join failed; saving without the separate sound")
                audioFile.delete()
            }
            if (uri == null) uri = MediaStoreHelper.saveJoinedVideo(activity, files, name)
            var separate = false
            if (uri == null && files.size > 1) {
                separate = true
                files.filter { it.length() > 0 }.forEachIndexed { i, f ->
                    MediaStoreHelper.copyVideoToGallery(activity, f, "${name}_part${i + 1}")?.let { uri = it }
                }
            }
            files.forEach { it.delete() }
            val saved = uri
            val bitmap = saved?.let { MediaStoreHelper.loadThumbnail(activity, it) }
            val recorded = saved?.let { MediaStoreHelper.recordedFrameRate(activity, it) }
            mainExecutor.execute {
                if (saved == null) {
                    toast = "Recording failed"
                } else {
                    lastCapture = LastCapture(saved, isVideo = true)
                    if (bitmap != null) thumbnail = bitmap
                    lastRecordingFps = recorded?.let { "%.1f fps (%d frames)".format(Locale.US, it.first, it.second) } ?: "unknown"
                    toast = when {
                        separate -> "Lenses recorded at different sizes · saved as ${files.size} videos"
                        files.size > 1 -> "Video saved · ${files.size} lenses joined"
                        else -> "Video saved"
                    }
                }
            }
        }
    }

    // endregion

    // region MegaCam Lab: Live Photo

    /*
     * In LIVE mode a 1080p video stream is recorded continuously into a cache file (the rolling buffer). On the
     * shutter, the full-quality photo is taken as usual, recording continues for LIVE_AFTER_MS, then the buffer is
     * finished and [shot - LIVE_BEFORE_MS, shot + LIVE_AFTER_MS] is cut out (from the keyframe before) and appended
     * to the photo as a Motion Photo. The buffer then restarts; it also restarts every LIVE_BUFFER_MAX_MS so the file
     * stays small while waiting.
     */
    private var liveRecording: Recording? = null
    private var liveFile: File? = null
    private var liveStartNanos = 0L
    private var liveShotNanos = 0L
    private var liveShotPending = false
    private var livePhotoUri: Uri? = null
    private var livePhotoDone = false
    private var liveClip: File? = null
    private var liveClipPresentationUs = 0L
    private var liveClipDone = false
    private var livePhotoSaved: ((Uri?) -> Unit)? = null
    private var liveGeneration = 0

    private fun startLiveBuffer() {
        if (mode != CaptureMode.LIVE || liveRecording != null) return
        val capture = videoCapture ?: return
        val generation = ++liveGeneration
        val file = File(activity.cacheDir, "live_buffer_$generation.mp4").also { it.delete() }
        liveFile = file
        liveStartNanos = 0L
        val hasMic = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val pending = capture.output.prepareRecording(activity, FileOutputOptions.Builder(file).build())
        liveRecording = try {
            (if (micEnabled && hasMic) pending.withAudioEnabled() else pending).start(mainExecutor) { event ->
                val recorded = event.recordingStats.recordedDurationNanos
                if (recorded > 0) {
                    val estimate = System.nanoTime() - recorded
                    if (liveStartNanos == 0L || estimate < liveStartNanos) liveStartNanos = estimate
                }
                if (event is VideoRecordEvent.Finalize) onLiveBufferFinished(file, generation)
            }
        } catch (e: Exception) {
            Log.w("Zoomify", "Live Photo buffer couldn't start", e); null
        }
        // Keep the buffer short while waiting for a shot.
        activity.lifecycleScope.launch {
            delay(LIVE_BUFFER_MAX_MS)
            if (generation == liveGeneration && !liveShotPending && liveRecording != null) liveRecording?.stop()
        }
    }

    private fun stopLiveBuffer() {
        liveGeneration++
        liveRecording?.stop()
        liveRecording = null
        if (liveShotPending && !liveClipDone) {
            // Interrupted mid-shot (mode change, app closed): keep the photo, without its clip.
            liveClip = null
            liveClipDone = true
            maybeFinishLivePhoto()
        }
    }

    private fun takeLivePhoto() {
        if (photoBusy || liveShotPending || imageCapture == null) return
        if (liveRecording == null) { takePhoto(); return }   // no buffer: an ordinary photo
        liveShotPending = true
        liveShotNanos = System.nanoTime()
        livePhotoUri = null; livePhotoDone = false
        liveClip = null; liveClipDone = false
        livePhotoSaved = { uri -> mainExecutor.execute { livePhotoUri = uri; livePhotoDone = true; maybeFinishLivePhoto() } }
        photoBusy = true
        captureNow()
        activity.lifecycleScope.launch {
            delay(LIVE_AFTER_MS)
            liveRecording?.stop()
        }
    }

    private fun onLiveBufferFinished(file: File, generation: Int) {
        // A buffer stopped by a rebind or mode change is stale: a newer one may already be running.
        if (generation != liveGeneration) { file.delete(); return }
        liveRecording = null
        if (!liveShotPending || liveClipDone) {
            file.delete()
            if (mode == CaptureMode.LIVE && !isRecording) startLiveBuffer()
            return
        }
        val start = liveStartNanos
        val shot = liveShotNanos
        ioExecutor.execute {
            val clip = File(activity.cacheDir, "live_clip.mp4").also { it.delete() }
            val shotUs = if (start > 0L) (shot - start) / 1000 else 0L
            val clipStart = MediaStoreHelper.trimClip(file, clip, shotUs - LIVE_BEFORE_MS * 1000, shotUs + LIVE_AFTER_MS * 1000)
            file.delete()
            mainExecutor.execute {
                liveClip = if (clipStart != null) clip else null
                liveClipPresentationUs = if (clipStart != null) (shotUs - clipStart).coerceAtLeast(0) else 0L
                liveClipDone = true
                maybeFinishLivePhoto()
                if (mode == CaptureMode.LIVE && !isRecording) startLiveBuffer()
            }
        }
    }

    private fun maybeFinishLivePhoto() {
        if (!liveShotPending || !livePhotoDone || !liveClipDone) return
        liveShotPending = false
        val uri = livePhotoUri
        val clip = liveClip
        val presentation = liveClipPresentationUs
        if (uri == null || clip == null) {
            if (uri != null) toast = "Photo saved · the live clip couldn't be made"
            clip?.delete()
            return
        }
        ioExecutor.execute {
            val ok = MediaStoreHelper.makeMotionPhoto(activity, uri, clip, presentation)
            clip.delete()
            mainExecutor.execute { toast = if (ok) "Live Photo saved" else "Photo saved · the live clip couldn't be added" }
        }
    }

    // endregion

    fun openLastInGallery() {
        val last = lastCapture ?: return
        val intent = Intent(Intent.ACTION_VIEW, last.uri)
            .setDataAndType(last.uri, if (last.isVideo) "video/*" else "image/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(intent)
        } catch (e: Exception) {
            toast = "No gallery app found"
        }
    }

    // endregion
}
