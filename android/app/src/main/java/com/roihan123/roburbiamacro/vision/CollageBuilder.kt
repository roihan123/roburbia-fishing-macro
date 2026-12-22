package com.roihan123.roburbiamacro.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.roihan123.roburbiamacro.model.IntRect
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Android Bitmap helpers for encoding cropped catch cards, downscaled disconnect
 * alert screenshots, and 2-column hourly 8-fish Discord collages — zero OpenCV needed.
 */
object CollageBuilder {

    fun encodeArgbToJpeg(
        argb: IntArray,
        w: Int,
        h: Int,
        crop: IntRect? = null,
        maxWidth: Int = 960,
        quality: Int = 86,
    ): ByteArray? {
        if (w <= 0 || h <= 0 || argb.size < w * h) return null
        val srcBitmap = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
        var working = srcBitmap
        try {
            if (crop != null) {
                val x = crop.x.coerceIn(0, w - 1)
                val y = crop.y.coerceIn(0, h - 1)
                val cw = crop.w.coerceAtMost(w - x)
                val ch = crop.h.coerceAtMost(h - y)
                if (cw > 0 && ch > 0) {
                    working = Bitmap.createBitmap(srcBitmap, x, y, cw, ch)
                }
            }
            if (working.width > maxWidth) {
                val scale = maxWidth.toFloat() / working.width.toFloat()
                val nh = max(1, (working.height * scale).toInt())
                val scaled = Bitmap.createScaledBitmap(working, maxWidth, nh, true)
                if (working !== srcBitmap) working.recycle()
                working = scaled
            }
            val out = ByteArrayOutputStream(32 * 1024)
            working.compress(Bitmap.CompressFormat.JPEG, quality, out)
            return out.toByteArray()
        } catch (_: Exception) {
            return null
        } finally {
            if (working !== srcBitmap) working.recycle()
            srcBitmap.recycle()
        }
    }

    fun buildHourlyCollage(jpegItems: List<ByteArray>, maxImages: Int = 8): ByteArray? {
        val recent = jpegItems.takeLast(maxImages)
        if (recent.isEmpty()) return null

        val bitmaps = recent.mapNotNull { bytes ->
            try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Exception) {
                null
            }
        }
        if (bitmaps.isEmpty()) return null

        val tileW = 320
        val tileH = 165
        val gap = 8
        val cols = if (bitmaps.size == 1) 1 else 2
        val rows = (bitmaps.size + cols - 1) / cols
        val canvasW = cols * tileW + (cols + 1) * gap
        val canvasH = rows * tileH + (rows + 1) * gap

        val collage = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(collage)
        canvas.drawColor(Color.rgb(10, 10, 12))
        val slotPaint = Paint().apply { color = Color.rgb(16, 16, 20) }
        val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        try {
            bitmaps.forEachIndexed { idx, bmp ->
                val r = idx / cols
                val c = idx % cols
                val x0 = gap + c * (tileW + gap)
                val y0 = gap + r * (tileH + gap)
                canvas.drawRect(x0.toFloat(), y0.toFloat(), (x0 + tileW).toFloat(), (y0 + tileH).toFloat(), slotPaint)

                val scale = min(tileW.toFloat() / bmp.width, tileH.toFloat() / bmp.height)
                val nw = max(1, (bmp.width * scale).toInt())
                val nh = max(1, (bmp.height * scale).toInt())
                val ox = x0 + (tileW - nw) / 2
                val oy = y0 + (tileH - nh) / 2
                canvas.drawBitmap(bmp, null, Rect(ox, oy, ox + nw, oy + nh), bmpPaint)
            }
            val out = ByteArrayOutputStream(64 * 1024)
            collage.compress(Bitmap.CompressFormat.JPEG, 86, out)
            return out.toByteArray()
        } finally {
            bitmaps.forEach { it.recycle() }
            collage.recycle()
        }
    }
}
