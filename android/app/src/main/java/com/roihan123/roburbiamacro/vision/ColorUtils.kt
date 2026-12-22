package com.roihan123.roburbiamacro.vision

/**
 * Pure integer RGB -> OpenCV-scale HSV conversion (H: 0..179, S: 0..255, V: 0..255).
 * Matches cv2.cvtColor(BGR2HSV) closely so all thresholds verified on real
 * Roblox Mobile screenshots behave identically with zero OpenCV dependency.
 */
object ColorUtils {

    /**
     * Converts packed ARGB pixels into flat ByteArrays of unsigned H, S, V values.
     * Access each byte with `arr[i].toInt() and 0xFF`.
     */
    fun argbToHsv(
        argb: IntArray,
        hOut: ByteArray,
        sOut: ByteArray,
        vOut: ByteArray,
    ) {
        val n = argb.size
        for (i in 0 until n) {
            val c = argb[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF

            val maxC = if (r >= g) (if (r >= b) r else b) else (if (g >= b) g else b)
            val minC = if (r <= g) (if (r <= b) r else b) else (if (g <= b) g else b)
            val delta = maxC - minC

            vOut[i] = maxC.toByte()
            if (maxC == 0 || delta == 0) {
                sOut[i] = 0
                hOut[i] = 0
            } else {
                val s = ((delta * 255) + (maxC ushr 1)) / maxC
                sOut[i] = s.coerceIn(0, 255).toByte()

                var hDeg = when (maxC) {
                    r -> ((g - b) * 60) / delta
                    g -> 120 + ((b - r) * 60) / delta
                    else -> 240 + ((r - g) * 60) / delta
                }
                if (hDeg < 0) hDeg += 360
                val h = (hDeg ushr 1).coerceIn(0, 179)
                hOut[i] = h.toByte()
            }
        }
    }

    /**
     * Extracts a rectangular ROI from a full ARGB frame into a new tightly packed IntArray.
     */
    fun cropArgb(
        frame: IntArray,
        frameW: Int,
        frameH: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
    ): Pair<IntArray, Pair<Int, Int>>? {
        val x1 = x.coerceIn(0, frameW)
        val y1 = y.coerceIn(0, frameH)
        val x2 = (x + w).coerceIn(0, frameW)
        val y2 = (y + h).coerceIn(0, frameH)
        val cw = x2 - x1
        val ch = y2 - y1
        if (cw <= 0 || ch <= 0) return null
        val out = IntArray(cw * ch)
        for (row in 0 until ch) {
            System.arraycopy(frame, (y1 + row) * frameW + x1, out, row * cw, cw)
        }
        return out to (cw to ch)
    }
}
