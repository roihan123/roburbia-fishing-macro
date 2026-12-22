package com.roihan123.roburbiamacro.engine

import com.roihan123.roburbiamacro.model.IntRect

/**
 * Unified touch injection interface implemented by both:
 *  - AccessibilityTouchController (no root, zero extra apps, chained willContinue strokes)
 *  - ShizukuTouchController (no root, optional Shizuku 60 Hz instant MotionEvent injection)
 */
interface TouchController {
    val modeName: String
    val isReady: Boolean
    val isHolding: Boolean

    fun pressAt(x: Float, y: Float)
    fun release()
    fun tapAt(x: Float, y: Float, holdMs: Long = 65L)
    fun forceRelease()
}

/**
 * Latest-frame screen ROI grabber abstraction backed by Android MediaProjection + ImageReader.
 */
interface FrameGrabber {
    val screenWidth: Int
    val screenHeight: Int
    val frameSequence: Long get() = 0L

    /**
     * Grabs the requested screen rectangle as tightly packed ARGB pixels.
     * Returns null if no frame is available yet or rect is out of bounds.
     */
    fun grabRect(rect: IntRect): Pair<IntArray, Pair<Int, Int>>?

    /**
     * Grabs the full current screen frame as ARGB pixels + (width, height).
     */
    fun grabFullFrame(): Pair<IntArray, Pair<Int, Int>>?
}
