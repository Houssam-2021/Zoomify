package com.zoomify.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.Executors

/**
 * MegaCam Lab, AI Zoom Enhance (experimental).
 *
 * At high digital zoom, a small on-device super-resolution model sharpens the photo. It works only from the pixels
 * that are there (no generative model that could invent a different subject), and every result is checked twice:
 *  - pixel check: shrunk back down, the enhanced photo must match the original; areas where the model added detail
 *    that isn't in the original fall back to a plain upscale;
 *  - subject check: an on-device image labeler must still see the same thing (a dog stays a dog), or nothing is saved.
 * The original photo is always kept; the enhanced one is saved next to it as a copy ("_AI").
 * Models are downloaded only when the user taps Download, over HTTPS from one fixed server, and installed only if
 * their SHA-256 fingerprint matches the one built into the app. Photos never leave the phone.
 */
data class AiModel(
    val id: String,
    val title: String,
    val about: String,
    val downloadBytes: Long,
    /** GAN-style models add more texture (sharper but less faithful): stricter pixel check. */
    val creative: Boolean,
    /** Why this phone can't use it (too little memory), or null. */
    val unavailableReason: String?,
    val slow: Boolean,
    val license: String,
)

class AiEnhanceResult(val bitmap: Bitmap?, val message: String)

interface AiZoomEngine {
    val models: List<AiModel>
    val recommendedId: String
    fun isInstalled(id: String): Boolean
    /** Blocking (call off the main thread). Returns null when installed, or why it wasn't. */
    fun download(id: String, onProgress: (Float) -> Unit): String?
    fun delete(id: String)
    /** Blocking. [maxWidth] × [maxHeight] bounds the output (the sensor's full size). */
    fun enhance(input: Bitmap, id: String, maxWidth: Int, maxHeight: Int): AiEnhanceResult
}

/** Compose-facing state for the Lab settings and the capture pipeline. */
class AiZoom(context: Context) {
    val engine: AiZoomEngine? = if (BuildConfig.LAB) AiZoomFactory.create(context) else null
    private val prefs = context.getSharedPreferences("megacam_ai", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val downloads = Executors.newSingleThreadExecutor()

    var enabled by mutableStateOf(engine != null && prefs.getBoolean("on", false)); private set
    var selectedId by mutableStateOf(prefs.getString("model", null) ?: engine?.recommendedId); private set
    var installed by mutableStateOf(installedNow()); private set
    /** Model id → download progress 0..1 (present while downloading). */
    var progress by mutableStateOf<Map<String, Float>>(emptyMap()); private set
    var notes by mutableStateOf<Map<String, String>>(emptyMap()); private set
    var lastResult by mutableStateOf<String?>(null)

    /** Enhancement runs from this digital zoom up (below it the crop is close to full resolution anyway). */
    val minDigitalZoom = 2f

    private fun installedNow(): Set<String> = engine?.models?.filter { engine.isInstalled(it.id) }?.map { it.id }?.toSet().orEmpty()

    fun toggle() {
        enabled = !enabled
        prefs.edit().putBoolean("on", enabled).apply()
    }

    fun select(id: String) {
        selectedId = id
        prefs.edit().putString("model", id).apply()
    }

    fun download(id: String) {
        val engine = engine ?: return
        if (id in progress) return
        progress = progress + (id to 0f)
        notes = notes - id
        downloads.execute {
            var last = 0L
            val error = engine.download(id) { p ->
                val now = System.currentTimeMillis()
                if (now - last > 150) { last = now; main.post { if (id in progress) progress = progress + (id to p) } }
            }
            main.post {
                progress = progress - id
                installed = installedNow()
                if (error == null) {
                    notes = notes + (id to "Installed · fingerprint verified")
                    if (selectedId == null || selectedId !in installed) select(id)
                } else {
                    notes = notes + (id to error)
                }
            }
        }
    }

    fun delete(id: String) {
        engine?.delete(id)
        installed = installedNow()
        notes = notes - id
    }

    /** The model to use for a photo at this digital zoom, or null (off, zoom too low, nothing installed). */
    fun modelFor(digitalZoom: Float): String? {
        if (engine == null || !enabled || digitalZoom < minDigitalZoom) return null
        return selectedId?.takeIf { it in installed }
    }
}
