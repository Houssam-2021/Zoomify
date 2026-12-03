package com.zoomify.camera

/** Portrait's person segmentation is a MegaCam Lab feature; this build has none. */
object SegmenterFactory {
    fun create(context: android.content.Context, stream: Boolean): PortraitSegmenter? = null
}
