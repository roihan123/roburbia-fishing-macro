package com.roihan123.roburbiamacro

import com.roihan123.roburbiamacro.vision.ColorUtils
import com.roihan123.roburbiamacro.vision.VisionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class VisionEngineTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun fillRect(buf: IntArray, w: Int, h: Int, x: Int, y: Int, rw: Int, rh: Int, color: Int) {
        val x1 = x.coerceIn(0, w)
        val y1 = y.coerceIn(0, h)
        val x2 = (x + rw).coerceIn(0, w)
        val y2 = (y + rh).coerceIn(0, h)
        for (ry in y1 until y2) {
            val off = ry * w
            for (rx in x1 until x2) {
                buf[off + rx] = color
            }
        }
    }

    @Test
    fun testRgbToHsvAccuracy() {
        val pixels = intArrayOf(
            rgb(255, 0, 0),     // Red -> H=0, S=255, V=255
            rgb(0, 255, 0),     // Green -> H=60, S=255, V=255
            rgb(0, 0, 255),     // Blue -> H=120, S=255, V=255
            rgb(255, 255, 255), // White -> H=0, S=0, V=255
            rgb(0, 0, 0),       // Black -> H=0, S=0, V=0
        )
        val h = ByteArray(pixels.size)
        val s = ByteArray(pixels.size)
        val v = ByteArray(pixels.size)
        ColorUtils.argbToHsv(pixels, h, s, v)

        assertEquals(0, h[0].toInt() and 0xFF)
        assertEquals(255, s[0].toInt() and 0xFF)
        assertEquals(60, h[1].toInt() and 0xFF)
        assertEquals(120, h[2].toInt() and 0xFF)
        assertEquals(0, s[3].toInt() and 0xFF)
        assertEquals(255, v[3].toInt() and 0xFF)
        assertEquals(0, v[4].toInt() and 0xFF)
    }

    @Test
    fun testActionButtonHookCastReelInLooseCrop() {
        // 1. Coral-orange HOOK button
        val hookW = 160
        val hookH = 160
        val hookBuf = IntArray(hookW * hookH) { rgb(55, 38, 25) }
        fillRect(hookBuf, hookW, hookH, 20, 20, 120, 120, rgb(225, 95, 65))
        val hookR = VisionEngine.analyzeActionButton(hookBuf, hookW, hookH)
        assertEquals("HOOK", hookR.label)
        assertTrue(hookR.isHook)

        // 2. Loose-cropped teal CAST button (4 white letter blocks inside circle)
        val w = 240
        val h = 240
        val castBuf = IntArray(w * h) { rgb(60, 40, 24) } // pier wood padding
        fillRect(castBuf, w, h, 35, 35, 170, 170, rgb(42, 145, 118)) // teal-green circle
        // Draw 4 letter blocks ("CAST") centered in the circle: width ~82, height 23 -> aspect ~3.5
        val letterXs = intArrayOf(78, 100, 122, 144)
        for (lx in letterXs) {
            fillRect(castBuf, w, h, lx, 108, 16, 23, rgb(248, 248, 248))
        }
        val castR = VisionEngine.analyzeActionButton(castBuf, w, h, barActive = false)
        assertEquals("CAST", castR.label)
        assertTrue(castR.isCast)

        // 3. Same green circle with barActive=true -> REEL
        val reelR = VisionEngine.analyzeActionButton(castBuf, w, h, barActive = true)
        assertEquals("REEL", reelR.label)

        // 4. Loose-cropped REEL IN button (6 letter blocks -> nLetters=6)
        val reelInBuf = IntArray(w * h) { rgb(60, 40, 24) }
        fillRect(reelInBuf, w, h, 35, 35, 170, 170, rgb(42, 145, 118))
        val riXs = intArrayOf(60, 78, 96, 114, 140, 158)
        for (lx in riXs) {
            fillRect(reelInBuf, w, h, lx, 108, 13, 22, rgb(248, 248, 248))
        }
        val riR = VisionEngine.analyzeActionButton(reelInBuf, w, h, barActive = false)
        assertEquals("REEL_IN", riR.label)
        assertTrue(riR.isReelIn)
    }

    @Test
    fun testCastPowerBarImmuneToPierWood() {
        val w = 500
        val h = 140
        // Fill background with realistic brown wooden pier (H~15, S~170, V~145)
        val buf = IntArray(w * h) { rgb(145, 96, 48) }

        // Plain pier wood MUST NOT trigger cast bar
        val emptyR = VisionEngine.analyzeCastBar(buf, w, h)
        assertFalse(emptyR.isVisible)

        // Draw a 400px-wide cast bar at x=50..450, y=50..86 filled 60% (240px)
        fillRect(buf, w, h, 50, 50, 400, 36, rgb(142, 85, 52))   // empty brown trough
        fillRect(buf, w, h, 50, 50, 140, 36, rgb(125, 195, 100)) // green left half
        fillRect(buf, w, h, 190, 50, 100, 36, rgb(225, 190, 75)) // yellow/orange up to 60% (240px)

        val r = VisionEngine.analyzeCastBar(buf, w, h)
        assertTrue("Cast bar should be visible", r.isVisible)
        assertTrue("Expected fill ~60%, got ${r.fillRatio}", r.fillRatio in 0.52f..0.68f)
    }

    @Test
    fun testFishingBarAmberBottomCapAndSkyGuard() {
        // 1. Daytime sky guard
        val sky = IntArray(80 * 350) { rgb(90, 175, 210) }
        val skyR = VisionEngine.analyzeFishingBar(sky, 80, 350, VisionEngine.BarTrackerState())
        assertFalse(skyR.panelActive)
        assertFalse(skyR.canEnterReeling)

        // 2. Real water column with fish silhouette AND amber catch bar resting flush at bottom
        val w = 140
        val h = 500
        val buf = IntArray(w * h) { rgb(210, 180, 130) } // wooden bezel around outside
        // Cyan water column x=20..120 (100px wide), y=20..480 (460px tall)
        fillRect(buf, w, h, 20, 20, 100, 460, rgb(65, 180, 230))
        // Dark fish silhouette around y=240..270
        fillRect(buf, w, h, 45, 245, 50, 24, rgb(18, 22, 28))
        // Amber catch bar: top cap y=330..345, bottom cap resting flush at y=462..478 (with 1px dark inner line at 460)
        fillRect(buf, w, h, 24, 330, 92, 16, rgb(225, 168, 72))
        fillRect(buf, w, h, 20, 460, 100, 2, rgb(35, 35, 40))
        fillRect(buf, w, h, 24, 462, 92, 18, rgb(225, 168, 72))

        val r = VisionEngine.analyzeFishingBar(buf, w, h, VisionEngine.BarTrackerState())
        assertTrue(r.isVisible)
        assertTrue(r.panelActive)
        assertTrue(r.fishDetected)
        assertTrue(r.barDetected)
        assertNotNull(r.fishY)
        assertNotNull(r.barCenter)
        assertNotNull(r.barHeight)
        assertTrue("Expected full amber bar height >0.25, got ${r.barHeight}", r.barHeight!! in 0.25f..0.42f)

        // 3. Whole FISH ON! wooden panel including blue sky & tan title header above water track
        val pw = 260
        val ph = 660
        val panel = IntArray(pw * ph) { rgb(95, 165, 225) } // blue sky background
        // Tan wooden panel frame x=20..240, y=90..640
        fillRect(panel, pw, ph, 20, 90, 220, 550, rgb(225, 195, 145))
        // Dark inner bezel around water track x=76..184, y=180..620
        fillRect(panel, pw, ph, 76, 174, 108, 452, rgb(32, 28, 24))
        // Cyan water column x=80..180, y=180..620 (440px tall)
        fillRect(panel, pw, ph, 80, 180, 100, 440, rgb(65, 180, 230))
        // Fish silhouette at y=360
        fillRect(panel, pw, ph, 105, 355, 50, 22, rgb(18, 22, 28))
        // Amber catch bar at bottom y=470..615
        fillRect(panel, pw, ph, 84, 470, 92, 16, rgb(225, 168, 72))
        fillRect(panel, pw, ph, 84, 600, 92, 16, rgb(225, 168, 72))

        val pr = VisionEngine.analyzeFishingBar(panel, pw, ph, VisionEngine.BarTrackerState())
        assertTrue("Whole panel should detect water bar", pr.panelActive)
        assertTrue("Whole panel should detect fish", pr.fishDetected)
        assertTrue("Whole panel barHeight should NOT swallow header, got ${pr.barHeight}", pr.barHeight!! in 0.25f..0.42f)
        assertTrue("Whole panel barCenter should be near bottom (>0.75), got ${pr.barCenter}", pr.barCenter!! > 0.75f)
    }

    @Test
    fun testCatchCardAutoCropAndRarities() {
        val cw = 480
        val ch = 240
        val padW = cw + 200
        val padH = ch + 180

        fun buildScene(pillColor: Int): IntArray {
            val scene = IntArray(padW * padH) { rgb(95, 145, 185) }
            // Tan parchment card (HSV ~20, 96, 240 -> RGB 240, 210, 150)
            fillRect(scene, padW, padH, 100, 90, cw, ch, rgb(240, 210, 150))
            // Dark wood border edge inside card
            fillRect(scene, padW, padH, 100, 90, cw, 6, rgb(160, 115, 68))
            // White Polaroid
            fillRect(scene, padW, padH, 135, 145, 160, 155, rgb(248, 248, 248))
            // Fish photo background
            fillRect(scene, padW, padH, 148, 165, 134, 90, rgb(140, 200, 235))
            // Rarity pill in top-left of Polaroid
            fillRect(scene, padW, padH, 134, 154, 106, 36, pillColor)
            return scene
        }

        // Uncommon green pill
        val uncR = VisionEngine.analyzeCatchCard(buildScene(rgb(58, 150, 95)), padW, padH)
        assertTrue(uncR.isVisible)
        assertEquals("Uncommon", uncR.rarity)
        assertNotNull(uncR.cropRect)

        // Common slate-gray pill (must NOT be misclassified as Legendary!)
        val comR = VisionEngine.analyzeCatchCard(buildScene(rgb(112, 128, 142)), padW, padH)
        assertTrue(comR.isVisible)
        assertEquals("Common", comR.rarity)
    }

    @Test
    fun testReelController60HzFastFishTracking() {
        fun simulate(fishFn: (Double) -> Double, hz: Int = 60): Double {
            val ctrl = VisionEngine.ReelController(kdBar = 0.14f, kdFish = 0.07f, gravityBias = 0.012f)
            val dt = 1.0 / hz
            var barY = 0.75
            var barV = 0.0
            val halfH = 0.12
            var inside = 0
            val total = 15 * hz
            for (step in 0 until total) {
                val t = step * dt
                val fishY = fishFn(t).coerceIn(0.05, 0.95)
                val hold = ctrl.update(barY.toFloat(), fishY.toFloat(), dt.toFloat())
                val accel = 2.4 + (if (hold) -5.0 else 0.0) - 0.8 * barV
                barV += accel * dt
                barY += barV * dt
                if (barY < halfH) {
                    barY = halfH
                    barV = maxOf(0.0, -barV * 0.15)
                } else if (barY > 1.0 - halfH) {
                    barY = 1.0 - halfH
                    barV = -abs(barV) * 0.35
                }
                if (abs(barY - fishY) <= halfH) inside++
            }
            return 100.0 * inside / total
        }

        val slowPct = simulate({ t -> 0.5 + 0.32 * sin(0.9 * t) })
        val fastPct = simulate({ t -> 0.5 + 0.38 * sin(2.4 * t) })
        val erraticPct = simulate({ t -> 0.5 + 0.28 * sin(1.7 * t) + 0.16 * cos(4.1 * t) })

        assertTrue("Slow fish tracking too low: $slowPct", slowPct >= 95.0)
        assertTrue("Fast sine tracking too low: $fastPct", fastPct >= 92.0)
        assertTrue("Erratic fish tracking too low: $erraticPct", erraticPct >= 80.0)
    }
}
