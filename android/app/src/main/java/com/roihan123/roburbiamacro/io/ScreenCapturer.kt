package com.roihan123.roburbiamacro.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import com.roihan123.roburbiamacro.engine.FrameGrabber
import com.roihan123.roburbiamacro.model.IntRect

/**
 * High-speed Android MediaProjection + ImageReader ROI capturer.
 *
 * Key Android 14/15/16 + landscape-gaming features:
 *  - Registers MediaProjection.Callback BEFORE createVirtualDisplay() (required API 34+).
 *  - Listens to DisplayManager changes and automatically resizes VirtualDisplay & ImageReader
 *    when the phone rotates from portrait setup UI to landscape Roblox (e.g., 1080x2400 -> 2400x1080).
 *  - Extracts only the small requested ROI from the latest RGBA_8888 ImageReader plane.
 */
class ScreenCapturer(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionStopped: () -> Unit,
) : FrameGrabber {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private val captureThread = HandlerThread("ScreenCaptureThread").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private val frameLock = Any()
    private var latestFrame: IntArray? = null
    private var latestW = 0
    private var latestH = 0

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var curWidth = 0
    private var curHeight = 0
    private var curDpi = DisplayMetrics.DENSITY_DEFAULT

    @Volatile
    private var closed = false

    override val screenWidth: Int
        get() = synchronized(frameLock) { if (latestW > 0) latestW else curWidth }

    override val screenHeight: Int
        get() = synchronized(frameLock) { if (latestH > 0) latestH else curHeight }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            close()
            onProjectionStopped()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && !closed) {
                captureHandler.post { checkAndResizeDisplay() }
            }
        }
    }

    fun start() {
        mediaProjection.registerCallback(projectionCallback, captureHandler)
        displayManager.registerDisplayListener(displayListener, captureHandler)
        captureHandler.post { createOrResizeDisplay() }
    }

    private fun readRealDisplaySpec(): Triple<Int, Int, Int> {
        val dpi = context.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1), dm.densityDpi)
        }
    }

    private fun checkAndResizeDisplay() {
        val (w, h, dpi) = readRealDisplaySpec()
        if (w != curWidth || h != curHeight) {
            createOrResizeDisplay(w, h, dpi)
        }
    }

    private fun createOrResizeDisplay(
        targetW: Int? = null,
        targetH: Int? = null,
        targetDpi: Int? = null,
    ) {
        if (closed) return
        val (w, h, dpi) = if (targetW != null && targetH != null && targetDpi != null) {
            Triple(targetW, targetH, targetDpi)
        } else {
            readRealDisplaySpec()
        }

        curWidth = w
        curHeight = h
        curDpi = dpi

        val oldReader = imageReader
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        newReader.setOnImageAvailableListener({ reader ->
            var img: Image? = null
            try {
                img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                consumeImage(img)
            } catch (_: Exception) {
            } finally {
                img?.close()
            }
        }, captureHandler)
        imageReader = newReader

        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "RoburbiaMacroCapture",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface,
                null,
                captureHandler,
            )
        } else {
            vd.resize(w, h, dpi)
            vd.surface = newReader.surface
        }

        oldReader?.setOnImageAvailableListener(null, null)
        oldReader?.close()
    }

    private fun consumeImage(image: Image) {
        val w = image.width
        val h = image.height
        val plane = image.planes[0]
        val buf = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val target = synchronized(frameLock) {
            if (latestFrame != null && latestW == w && latestH == h) {
                latestFrame!!
            } else {
                IntArray(w * h)
            }
        }

        val rowBytes = ByteArray(rowStride)
        for (y in 0 until h) {
            buf.position(y * rowStride)
            val toRead = minOf(rowStride, buf.remaining())
            buf.get(rowBytes, 0, toRead)
            val dstRow = y * w
            var srcOff = 0
            for (x in 0 until w) {
                val r = rowBytes[srcOff].toInt() and 0xFF
                val g = rowBytes[srcOff + 1].toInt() and 0xFF
                val b = rowBytes[srcOff + 2].toInt() and 0xFF
                target[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                srcOff += pixelStride
            }
        }

        synchronized(frameLock) {
            latestFrame = target
            latestW = w
            latestH = h
        }
    }

    override fun grabRect(rect: IntRect): Pair<IntArray, Pair<Int, Int>>? {
        synchronized(frameLock) {
            val frame = latestFrame ?: return null
            val fw = latestW
            val fh = latestH
            val x1 = rect.x.coerceIn(0, fw)
            val y1 = rect.y.coerceIn(0, fh)
            val x2 = rect.right.coerceIn(0, fw)
            val y2 = rect.bottom.coerceIn(0, fh)
            val cw = x2 - x1
            val ch = y2 - y1
            if (cw <= 0 || ch <= 0) return null
            val out = IntArray(cw * ch)
            for (r in 0 until ch) {
                System.arraycopy(frame, (y1 + r) * fw + x1, out, r * cw, cw)
            }
            return out to (cw to ch)
        }
    }

    override fun grabFullFrame(): Pair<IntArray, Pair<Int, Int>>? {
        synchronized(frameLock) {
            val frame = latestFrame ?: return null
            return frame.copyOf() to (latestW to latestH)
        }
    }

    fun grabFullBitmap(): Bitmap? {
        val snap = grabFullFrame() ?: return null
        val (pixels, dim) = snap
        return Bitmap.createBitmap(pixels, dim.first, dim.second, Bitmap.Config.ARGB_8888)
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        captureHandler.post {
            runCatching { virtualDisplay?.release() }
            virtualDisplay = null
            runCatching {
                imageReader?.setOnImageAvailableListener(null, null)
                imageReader?.close()
            }
            imageReader = null
            runCatching { mediaProjection.stop() }
            captureThread.quitSafely()
        }
    }
}
