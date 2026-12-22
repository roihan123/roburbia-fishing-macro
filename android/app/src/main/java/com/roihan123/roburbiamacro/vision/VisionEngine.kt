package com.roihan123.roburbiamacro.vision

import com.roihan123.roburbiamacro.model.IntRect
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin computer-vision detectors and PD predictive controller for the
 * Roburbia (Roblox) mobile fishing minigame.
 *
 * Includes all 4 mobile-verified improvements:
 *  1. Action Button auto-tightens onto the green circle so loose finger boxes still classify cleanly.
 *  2. Cast Power Bar locates its vertical band from green pixels first (immune to wooden pier behind it).
 *  3. FISH ON! Water Bar extends bounds across flush top/bottom amber catch-bar caps.
 *  4. Catch Result Card excludes dark wood borders and avoids Clock-Out top-bar overlap.
 */
object VisionEngine {

    val RARITY_COLORS: Map<String, Int> = mapOf(
        "Common" to 0x94A3B8,
        "Uncommon" to 0x22C55E,
        "Rare" to 0x3B82F6,
        "Epic" to 0xA855F7,
        "Legendary" to 0xF59E0B,
        "Mythic" to 0xEF4444,
        "Caught" to 0x3B82F6,
    )

    // -----------------------------------------------------------------------
    // 1. Action Button Detector (CAST / REEL_IN / HOOK / REEL / BUSY / NONE)
    // -----------------------------------------------------------------------

    data class ButtonReading(
        val label: String,
        val isHook: Boolean,
        val isGreen: Boolean,
        val isCast: Boolean,
        val isReelIn: Boolean,
        val orangeRatio: Float,
        val greenRatio: Float,
        val letterCount: Int = 0,
        val wordAspect: Float = 0f,
    )

    private data class LetterBox(val x: Int, val y: Int, val bw: Int, val bh: Int, val area: Int)

    fun analyzeActionButton(
        argb: IntArray?,
        w: Int,
        h: Int,
        barActive: Boolean = false,
    ): ButtonReading {
        if (argb == null || argb.size < w * h || h < 16 || w < 16) {
            return ButtonReading("NONE", false, false, false, false, 0f, 0f)
        }
        val n = w * h
        val hArr = ByteArray(n)
        val sArr = ByteArray(n)
        val vArr = ByteArray(n)
        ColorUtils.argbToHsv(argb, hArr, sArr, vArr)

        var orangeCount = 0
        var greenCount = 0
        var gx1 = w
        var gx2 = -1
        var gy1 = h
        var gy2 = -1

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val i = rowOff + x
                val hv = hArr[i].toInt() and 0xFF
                val sv = sArr[i].toInt() and 0xFF
                val vv = vArr[i].toInt() and 0xFF

                if (sv >= 95 && vv >= 130 && (hv <= 20 || hv >= 163)) {
                    orangeCount++
                }
                if (hv in 60..96 && sv >= 75 && vv >= 70) {
                    greenCount++
                    if (x < gx1) gx1 = x
                    if (x > gx2) gx2 = x
                    if (y < gy1) gy1 = y
                    if (y > gy2) gy2 = y
                }
            }
        }

        val orangeRatio = orangeCount.toFloat() / n.toFloat()
        val greenRatio = greenCount.toFloat() / n.toFloat()

        if (orangeRatio >= 0.11f && orangeRatio > greenRatio * 1.4f) {
            return ButtonReading("HOOK", true, false, false, false, orangeRatio, greenRatio)
        }
        if (greenRatio < 0.11f) {
            return ButtonReading("NONE", false, false, false, false, orangeRatio, greenRatio)
        }
        if (barActive) {
            return ButtonReading("REEL", false, true, false, false, orangeRatio, greenRatio)
        }

        val cw = (gx2 - gx1) + 1
        val ch = (gy2 - gy1) + 1
        if (cw < 16 || ch < 16) {
            return ButtonReading("BUSY", false, true, false, false, orangeRatio, greenRatio)
        }

        // Restrict letter search to upper 78% inside the green circle's own bounding box
        val uh = max(14, (ch * 0.78f).toInt()).coerceAtMost(ch)
        val uw = cw
        val white = BooleanArray(uw * uh)
        for (ry in 0 until uh) {
            val srcRow = (gy1 + ry) * w + gx1
            val dstRow = ry * uw
            for (rx in 0 until uw) {
                val si = srcRow + rx
                val sv = sArr[si].toInt() and 0xFF
                val vv = vArr[si].toInt() and 0xFF
                white[dstRow + rx] = sv < 58 && vv > 200
            }
        }

        // Connected components via iterative 8-connected BFS
        val visited = BooleanArray(uw * uh)
        val queue = IntArray(uw * uh)
        val letters = ArrayList<LetterBox>(16)

        val minH = max(6, (ch * 0.09f).toInt())
        val maxH = max(minH + 6, (ch * 0.44f).toInt())
        val maxW = max(8, (cw * 0.30f).toInt())

        for (ry in 0 until uh) {
            for (rx in 0 until uw) {
                val startIdx = ry * uw + rx
                if (!white[startIdx] || visited[startIdx]) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var minX = rx
                var maxX = rx
                var minY = ry
                var maxY = ry
                var area = 0

                while (head < tail) {
                    val cur = queue[head++]
                    val cy = cur / uw
                    val cx = cur % uw
                    area++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    for (dy in -1..1) {
                        val ny = cy + dy
                        if (ny < 0 || ny >= uh) continue
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nx = cx + dx
                            if (nx < 0 || nx >= uw) continue
                            val ni = ny * uw + nx
                            if (white[ni] && !visited[ni]) {
                                visited[ni] = true
                                queue[tail++] = ni
                            }
                        }
                    }
                }

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (area < 12) continue
                // Reject white circular rim touching the crop edge
                if (minY <= 1 || maxY >= uh - 2 || minX <= 1 || maxX >= uw - 2) continue
                if (bh < minH || bh > maxH || bw > maxW) continue
                letters.add(LetterBox(minX, minY, bw, bh, area))
            }
        }

        var nLetters = 0
        var wordAspect = 0f
        if (letters.isNotEmpty()) {
            val tallestH = letters.maxOf { it.bh }
            val mainCandidates = letters.filter { it.bh >= tallestH * 0.72f }
            val ys = mainCandidates.map { it.y + it.bh * 0.5f }.sorted()
            val medY = if (ys.size % 2 == 1) {
                ys[ys.size / 2]
            } else {
                0.5f * (ys[ys.size / 2 - 1] + ys[ys.size / 2])
            }
            val tol = max(6f, tallestH * 0.65f)
            val line = mainCandidates.filter { abs((it.y + it.bh * 0.5f) - medY) <= tol }
            if (line.isNotEmpty()) {
                val lx1 = line.minOf { it.x }
                val lx2 = line.maxOf { it.x + it.bw }
                val ly1 = line.minOf { it.y }
                val ly2 = line.maxOf { it.y + it.bh }
                nLetters = line.size
                wordAspect = (lx2 - lx1).toFloat() / max(1, ly2 - ly1).toFloat()
            }
        }

        if (nLetters >= 5 || wordAspect >= 4.15f) {
            return ButtonReading("REEL_IN", false, true, false, true, orangeRatio, greenRatio, nLetters, wordAspect)
        }
        if (nLetters >= 2 && wordAspect >= 1.60f) {
            return ButtonReading("CAST", false, true, true, false, orangeRatio, greenRatio, nLetters, wordAspect)
        }
        return ButtonReading("BUSY", false, true, false, false, orangeRatio, greenRatio, nLetters, wordAspect)
    }

    // -----------------------------------------------------------------------
    // 2. Cast Power Bar Detector (horizontal green -> yellow -> orange meter)
    // -----------------------------------------------------------------------

    data class CastBarReading(
        val isVisible: Boolean,
        val fillRatio: Float,
        val slotBox: IntRect? = null,
    )

    fun analyzeCastBar(argb: IntArray?, w: Int, h: Int): CastBarReading {
        if (argb == null || argb.size < w * h || h < 8 || w < 24) {
            return CastBarReading(false, 0f, null)
        }
        val n = w * h
        val hArr = ByteArray(n)
        val sArr = ByteArray(n)
        val vArr = ByteArray(n)
        ColorUtils.argbToHsv(argb, hArr, sArr, vArr)

        val greenStart = BooleanArray(n)
        val filled = BooleanArray(n)
        val slotMask = BooleanArray(n)
        val rowFilledCount = IntArray(h)

        for (y in 0 until h) {
            val rowOff = y * w
            var rCount = 0
            for (x in 0 until w) {
                val i = rowOff + x
                val hv = hArr[i].toInt() and 0xFF
                val sv = sArr[i].toInt() and 0xFF
                val vv = vArr[i].toInt() and 0xFF

                val isGs = hv in 32..72 && sv >= 95 && vv >= 160
                val isGy = hv in 25..72 && sv >= 95 && vv >= 165
                val isOr = hv in 7..24 && sv >= 150 && vv >= 175
                val isFill = isGy || isOr
                val isTroughDark = hv in 8..22 && sv >= 120 && vv in 95..172
                val isTroughRim = hv in 12..25 && sv in 75..150 && vv >= 205

                greenStart[i] = isGs
                filled[i] = isFill
                slotMask[i] = isFill || isTroughDark || isTroughRim
                if (isFill) rCount++
            }
            rowFilledCount[y] = rCount
        }

        // Step 1: Find vertical row band using ONLY filled pixels (immune to wooden pier above/below)
        val minRowPx = max(8, (w * 0.05f).toInt())
        var bestY1 = 0
        var bestY2 = -1
        var curY1 = -1
        var curY2 = -1
        for (y in 0 until h) {
            if (rowFilledCount[y] >= minRowPx) {
                if (curY1 == -1) {
                    curY1 = y
                    curY2 = y
                } else if (y <= curY2 + 2) {
                    curY2 = y
                } else {
                    if ((curY2 - curY1) > (bestY2 - bestY1)) {
                        bestY1 = curY1
                        bestY2 = curY2
                    }
                    curY1 = y
                    curY2 = y
                }
            }
        }
        if (curY1 != -1 && (curY2 - curY1) > (bestY2 - bestY1)) {
            bestY1 = curY1
            bestY2 = curY2
        }
        val y1 = bestY1
        val y2 = bestY2 + 1
        val bh = y2 - y1
        if (bh < 4) return CastBarReading(false, 0f, null)

        // Core middle 55% strip avoids top/bottom border bevel transitions
        val padY = max(1, (bh * 0.22f).toInt())
        val cy1 = (y1 + padY).coerceAtMost(y2 - 1)
        val cy2 = max(cy1 + 2, y2 - padY).coerceAtMost(h)
        val coreH = (cy2 - cy1).coerceAtLeast(1)

        // Locate leftmost green start column in the core strip
        var greenColsCount = 0
        var gxStart = -1
        for (x in 0 until w) {
            var gs = 0
            for (y in cy1 until cy2) {
                if (greenStart[y * w + x]) gs++
            }
            if (gs.toFloat() / coreH >= 0.35f) {
                if (gxStart == -1) gxStart = x
                greenColsCount++
            }
        }
        if (greenColsCount < 6 || gxStart == -1) return CastBarReading(false, 0f, null)

        // Step 2: Trace contiguous slot (filled | brown trough | cream rim) from gxStart
        val colSlot = BooleanArray(w)
        val colFill = BooleanArray(w)
        for (x in 0 until w) {
            var sc = 0
            var fc = 0
            for (y in cy1 until cy2) {
                val idx = y * w + x
                if (slotMask[idx]) sc++
                if (filled[idx]) fc++
            }
            colSlot[x] = sc.toFloat() / coreH >= 0.45f
            colFill[x] = fc.toFloat() / coreH >= 0.38f
        }

        var x1 = gxStart
        var gap = 0
        for (c in gxStart downTo 0) {
            if (colSlot[c]) {
                x1 = c
                gap = 0
            } else {
                gap++
                if (gap > 3) break
            }
        }
        var x2 = gxStart
        gap = 0
        for (c in gxStart until w) {
            if (colSlot[c]) {
                x2 = c
                gap = 0
            } else {
                gap++
                if (gap > 3) break
            }
        }
        val slotW = (x2 - x1) + 1
        if (slotW < 20) return CastBarReading(false, 0f, null)

        // Confirm green start on left 22% of slot
        val leftW = max(6, (slotW * 0.22f).toInt()).coerceAtMost(slotW)
        var leftGs = 0
        for (y in cy1 until cy2) {
            val rowOff = y * w
            for (x in x1 until x1 + leftW) {
                if (greenStart[rowOff + x]) leftGs++
            }
        }
        if (leftGs.toFloat() / (coreH * leftW) < 0.15f) {
            return CastBarReading(false, 0f, null)
        }

        val scanLeftMax = min(slotW, max(6, (slotW * 0.18f).toInt()))
        var firstIdx = -1
        for (i in 0 until scanLeftMax) {
            if (colFill[x1 + i]) {
                firstIdx = i
                break
            }
        }
        if (firstIdx == -1) return CastBarReading(false, 0f, null)

        var lastFilled = firstIdx
        gap = 0
        for (i in firstIdx until slotW) {
            if (colFill[x1 + i]) {
                lastFilled = i
                gap = 0
            } else {
                gap++
                if (gap > 3) break
            }
        }

        val fillRatio = ((lastFilled + 1).toFloat() / slotW.toFloat()).coerceIn(0f, 1f)
        return CastBarReading(true, fillRatio, IntRect(x1, y1, slotW, bh))
    }

    // -----------------------------------------------------------------------
    // 3. Reeling Water Bar, Catch Bar (Lime & Amber), and 3-Tier Fish Detector
    // -----------------------------------------------------------------------

    data class BarReading(
        val isVisible: Boolean,
        val waterRatio: Float,
        val fishDetected: Boolean,
        val barDetected: Boolean,
        val fishYPx: Float? = null,
        val barTopPx: Float? = null,
        val barBottomPx: Float? = null,
        val barCenterPx: Float? = null,
        val fishY: Float? = null,
        val barCenter: Float? = null,
        val barHeight: Float? = null,
    ) {
        val panelActive: Boolean get() = isVisible && barDetected
        val canEnterReeling: Boolean get() = isVisible && barDetected
    }

    class BarTrackerState {
        var estBarHeightPx: Float? = null
        var prevBarTopPx: Float? = null
        var prevBarBottomPx: Float? = null
        var prevBarCenterPx: Float? = null
        var prevFishYPx: Float? = null

        fun reset() {
            estBarHeightPx = null
            prevBarTopPx = null
            prevBarBottomPx = null
            prevBarCenterPx = null
            prevFishYPx = null
        }
    }

    private data class Blob1D(val start: Int, val end: Int, val center: Float, val mass: Float)

    private fun best1DBlob(
        counts: IntArray,
        minRowCount: Int,
        maxGap: Int = 2,
        preferY: Float? = null,
    ): Blob1D? {
        val segments = ArrayList<Blob1D>(8)
        var segStart = -1
        var segEnd = -1

        fun flushSegment(s: Int, e: Int) {
            var mass = 0.0
            var wSum = 0.0
            for (r in s..e) {
                val c = counts[r].toDouble()
                mass += c
                wSum += r * c
            }
            if (mass > 0.0) {
                segments.add(Blob1D(s, e, (wSum / mass).toFloat(), mass.toFloat()))
            }
        }

        for (r in counts.indices) {
            if (counts[r] >= minRowCount) {
                if (segStart == -1) {
                    segStart = r
                    segEnd = r
                } else if (r - segEnd <= maxGap + 1) {
                    segEnd = r
                } else {
                    flushSegment(segStart, segEnd)
                    segStart = r
                    segEnd = r
                }
            }
        }
        if (segStart != -1) flushSegment(segStart, segEnd)
        if (segments.isEmpty()) return null
        if (segments.size == 1 || preferY == null) {
            return segments.maxBy { it.mass }
        }
        val hScale = max(1, counts.size).toFloat()
        return segments.maxBy { seg ->
            val bonus = max(0f, 1f - abs(seg.center - preferY) / (0.35f * hScale))
            seg.mass * (1f + 0.25f * bonus)
        }
    }

    fun analyzeFishingBar(
        argb: IntArray?,
        fw: Int,
        fh: Int,
        tracker: BarTrackerState? = null,
    ): BarReading {
        if (argb == null || argb.size < fw * fh || fh < 20 || fw < 10) {
            return BarReading(false, 0f, false, false)
        }
        val n = fw * fh
        val hArr = ByteArray(n)
        val sArr = ByteArray(n)
        val vArr = ByteArray(n)
        ColorUtils.argbToHsv(argb, hArr, sArr, vArr)

        val waterMask = BooleanArray(n)
        val limeMask = BooleanArray(n)
        val amberMask = BooleanArray(n)
        val colWaterCounts = IntArray(fw)

        for (y in 0 until fh) {
            val rowOff = y * fw
            for (x in 0 until fw) {
                val i = rowOff + x
                val hv = hArr[i].toInt() and 0xFF
                val sv = sArr[i].toInt() and 0xFF
                val vv = vArr[i].toInt() and 0xFF

                val isWater = hv in 84..116 && ((sv >= 72 && vv >= 130) || (sv >= 48 && vv >= 200))
                val isLime = hv in 42..75 && sv >= 80 && vv >= 165
                val isAmber = sv >= 120 && vv >= 175 && (hv in 10..32 || hv >= 148)

                waterMask[i] = isWater
                limeMask[i] = isLime
                amberMask[i] = isAmber
                if (isWater) colWaterCounts[x]++
            }
        }

        // Find widest contiguous water column run
        val minWaterCols = max(10, (fw * 0.16f).toInt())
        var waterColTotal = 0
        var bestX1 = -1
        var bestX2 = -1
        var curX1 = -1
        var curX2 = -1
        for (x in 0 until fw) {
            if (colWaterCounts[x].toFloat() / fh >= 0.30f) {
                waterColTotal++
                if (curX1 == -1) {
                    curX1 = x
                    curX2 = x
                } else if (x <= curX2 + 2) {
                    curX2 = x
                } else {
                    if (bestX1 == -1 || (curX2 - curX1) > (bestX2 - bestX1)) {
                        bestX1 = curX1
                        bestX2 = curX2
                    }
                    curX1 = x
                    curX2 = x
                }
            }
        }
        if (curX1 != -1 && (bestX1 == -1 || (curX2 - curX1) > (bestX2 - bestX1))) {
            bestX1 = curX1
            bestX2 = curX2
        }
        if (waterColTotal < minWaterCols || bestX1 == -1) {
            return BarReading(false, 0f, false, false)
        }
        val x1 = bestX1
        val x2 = bestX2 + 1
        val innerW = x2 - x1
        if (innerW < 12) return BarReading(false, 0f, false, false)

        // Find vertical rows with water | lime coverage >= 30%
        var trackRowCount = 0
        var y1 = -1
        var y2 = -1
        for (y in 0 until fh) {
            val rowOff = y * fw
            var hits = 0
            for (x in x1 until x2) {
                val i = rowOff + x
                if (waterMask[i] || limeMask[i]) hits++
            }
            if (hits.toFloat() / innerW >= 0.30f) {
                trackRowCount++
                if (y1 == -1) y1 = y
                y2 = y + 1
            }
        }
        if (trackRowCount < max(30, (fh * 0.30f).toInt()) || y1 == -1) {
            return BarReading(false, 0f, false, false)
        }

        // Extend y1 up / y2 down across any flush amber catch bar cap (skip 1-2px inner outline, stop at >=3 dark bezel rows)
        val maxExt = max(18, ((y2 - y1) * 0.08f).toInt())

        fun scanAmberExt(startRow: Int, endExclusive: Int, step: Int): Int {
            var best = startRow
            var gap = 0
            var darkRun = 0
            var ambHits = 0
            var r = startRow
            while ((step > 0 && r < endExclusive) || (step < 0 && r > endExclusive)) {
                val rowOff = r * fw
                var ambC = 0
                var darkC = 0
                for (x in x1 until x2) {
                    val i = rowOff + x
                    if (amberMask[i]) ambC++
                    if ((vArr[i].toInt() and 0xFF) < 115) darkC++
                }
                if (ambC.toFloat() / innerW >= 0.40f) {
                    best = r + if (step > 0) 1 else 0
                    gap = 0
                    darkRun = 0
                    ambHits++
                } else {
                    gap++
                    if (darkC.toFloat() / innerW >= 0.45f) {
                        darkRun++
                        if (darkRun >= 3) break
                    } else {
                        darkRun = 0
                    }
                    if (gap > 5) break
                }
                r += step
            }
            return if (ambHits >= 3) best else startRow
        }

        y2 = scanAmberExt(y2, min(fh, y2 + maxExt), 1)
        if (y1 > 0) {
            y1 = scanAmberExt(y1 - 1, max(-1, y1 - 1 - maxExt), -1)
        }

        val innerH = y2 - y1
        if (innerH < max(36, (innerW * 1.8f).toInt())) {
            return BarReading(false, 0f, false, false)
        }

        var innerWater = 0
        for (y in y1 until y2) {
            val rowOff = y * fw
            for (x in x1 until x2) {
                if (waterMask[rowOff + x]) innerWater++
            }
        }
        val waterRatio = innerWater.toFloat() / (innerW * innerH).toFloat()
        if (waterRatio < 0.32f) {
            return BarReading(false, 0f, false, false)
        }

        val prevFy = tracker?.prevFishYPx

        // 1. Multi-tier Fish Silhouette Detector (center 68% width excludes dark side rails)
        val pad = max(3, (innerW * 0.16f).toInt())
        val fx1 = x1 + pad
        val fx2 = max(fx1 + 1, x2 - pad)
        val fWidth = fx2 - fx1

        var fishYRel: Float? = null

        // Tier 1: Crisp dark fish silhouette (V < 88)
        val darkCounts = IntArray(innerH)
        for (ry in 0 until innerH) {
            val rowOff = (y1 + ry) * fw
            var dc = 0
            for (x in fx1 until fx2) {
                if ((vArr[rowOff + x].toInt() and 0xFF) < 88) dc++
            }
            darkCounts[ry] = dc
        }
        val t1 = best1DBlob(darkCounts, minRowCount = 2, maxGap = 2, preferY = prevFy)
        if (t1 != null && ((t1.end - t1.start + 1) >= 3 || t1.mass >= 7f)) {
            fishYRel = t1.center
        }

        // Tier 2: Motion-blurred fast fish (V < 118 and local brightness drop >= 52 from row p80)
        if (fishYRel == null) {
            val blurCounts = IntArray(innerH)
            val rowVals = IntArray(fWidth)
            for (ry in 0 until innerH) {
                val rowOff = (y1 + ry) * fw
                for (i in 0 until fWidth) {
                    rowVals[i] = vArr[rowOff + fx1 + i].toInt() and 0xFF
                }
                rowVals.sort()
                val p80 = rowVals[((fWidth - 1) * 0.80f).toInt()]
                var bc = 0
                for (i in 0 until fWidth) {
                    val vv = vArr[rowOff + fx1 + i].toInt() and 0xFF
                    if (vv < 118 && (p80 - vv) >= 52) bc++
                }
                blurCounts[ry] = bc
            }
            val t2 = best1DBlob(blurCounts, minRowCount = 2, maxGap = 3, preferY = prevFy)
            if (t2 != null && ((t2.end - t2.start + 1) >= 3 || t2.mass >= 8f)) {
                fishYRel = t2.center
            }
        }

        // Tier 3: Bright white circular bubble ring around fish
        if (fishYRel == null) {
            val whiteCounts = IntArray(innerH)
            val skipTop = max(1, (innerH * 0.05f).toInt())
            for (ry in skipTop until innerH) {
                val rowOff = (y1 + ry) * fw
                var wc = 0
                for (x in fx1 until fx2) {
                    val idx = rowOff + x
                    val sv = sArr[idx].toInt() and 0xFF
                    val vv = vArr[idx].toInt() and 0xFF
                    if (sv < 40 && vv > 232) wc++
                }
                whiteCounts[ry] = wc
            }
            val t3 = best1DBlob(
                whiteCounts,
                minRowCount = max(3, (fWidth * 0.14f).toInt()),
                maxGap = 4,
                preferY = prevFy,
            )
            if (t3 != null && (t3.end - t3.start) >= 5) {
                fishYRel = t3.center
            }
        }

        // 2. Catch Bar Caps (Lime-green primary, Amber-orange secondary)
        val minCapWidth = max(4, (innerW * 0.22f).toInt())
        val rawCapRows = ArrayList<Int>(48)

        for (ry in 0 until innerH) {
            val rowOff = (y1 + ry) * fw
            var lc = 0
            for (x in x1 until x2) {
                val idx = rowOff + x
                val hv = hArr[idx].toInt() and 0xFF
                val sv = sArr[idx].toInt() and 0xFF
                val vv = vArr[idx].toInt() and 0xFF
                if (hv in 42..75 && sv >= 80 && vv >= 168) lc++
            }
            if (lc >= minCapWidth) rawCapRows.add(ry)
        }

        if (rawCapRows.size < 2) {
            rawCapRows.clear()
            for (ry in 0 until innerH) {
                val rowOff = (y1 + ry) * fw
                var ac = 0
                for (x in x1 until x2) {
                    if (amberMask[rowOff + x]) ac++
                }
                if (ac >= minCapWidth) rawCapRows.add(ry)
            }
        }

        // Filter isolated 1-row specks
        val capRows = ArrayList<Int>(rawCapRows.size)
        if (rawCapRows.size >= 2) {
            for (idx in rawCapRows.indices) {
                val r = rawCapRows[idx]
                val hasPrev = idx > 0 && (r - rawCapRows[idx - 1]) <= 3
                val hasNext = idx + 1 < rawCapRows.size && (rawCapRows[idx + 1] - r) <= 3
                if (hasPrev || hasNext) capRows.add(r)
            }
        }
        val finalCaps = if (capRows.isNotEmpty()) capRows else rawCapRows

        var barTopRel: Float? = null
        var barBottomRel: Float? = null
        var barCenterRel: Float? = null

        if (finalCaps.size >= 2) {
            val rawTop = finalCaps.first().toFloat()
            val rawBottom = finalCaps.last().toFloat()
            val span = rawBottom - rawTop
            val estH = tracker?.estBarHeightPx

            if (estH != null && span < estH * 0.55f) {
                val midCap = 0.5f * (rawTop + rawBottom)
                val prevTop = tracker.prevBarTopPx
                val prevBot = tracker.prevBarBottomPx
                if (prevTop != null && prevBot != null) {
                    if (abs(rawTop - prevTop) <= abs(rawBottom - prevBot)) {
                        barTopRel = rawTop
                        barBottomRel = min((innerH - 1).toFloat(), rawTop + estH)
                    } else {
                        barBottomRel = rawBottom
                        barTopRel = max(0f, rawBottom - estH)
                    }
                } else {
                    barTopRel = max(0f, midCap - estH * 0.5f)
                    barBottomRel = min((innerH - 1).toFloat(), midCap + estH * 0.5f)
                }
            } else if (span >= max(16f, innerH * 0.10f) && span <= innerH * 0.72f) {
                barTopRel = rawTop
                barBottomRel = rawBottom
                if (tracker != null) {
                    tracker.estBarHeightPx = if (tracker.estBarHeightPx == null) {
                        span
                    } else {
                        0.85f * tracker.estBarHeightPx!! + 0.15f * span
                    }
                }
            } else {
                barTopRel = rawTop
                barBottomRel = rawBottom
            }
            barCenterRel = 0.5f * (barTopRel + barBottomRel)
        }

        if (tracker != null) {
            if (barCenterRel != null) {
                tracker.prevBarTopPx = barTopRel
                tracker.prevBarBottomPx = barBottomRel
                tracker.prevBarCenterPx = barCenterRel
            }
            if (fishYRel != null) {
                tracker.prevFishYPx = fishYRel
            }
        }

        val barHeightNorm = if (barTopRel != null && barBottomRel != null) {
            (barBottomRel - barTopRel) / innerH.toFloat()
        } else null

        return BarReading(
            isVisible = true,
            waterRatio = waterRatio,
            fishDetected = fishYRel != null,
            barDetected = barCenterRel != null,
            fishYPx = fishYRel?.let { y1 + it },
            barTopPx = barTopRel?.let { y1 + it },
            barBottomPx = barBottomRel?.let { y1 + it },
            barCenterPx = barCenterRel?.let { y1 + it },
            fishY = fishYRel?.let { it / innerH.toFloat() },
            barCenter = barCenterRel?.let { it / innerH.toFloat() },
            barHeight = barHeightNorm,
        )
    }

    // -----------------------------------------------------------------------
    // 4. Catch Result Card Detector, Auto-Cropper & Rarity Classifier
    // -----------------------------------------------------------------------

    data class CatchCardReading(
        val isVisible: Boolean,
        val cropRect: IntRect? = null,
        val rarity: String = "Caught",
        val embedColor: Int = 0x3B82F6,
        val tanRatio: Float = 0f,
        val whiteRatio: Float = 0f,
    )

    /**
     * Separable 1D box morph (dilation when `dilate=true`, erosion when `dilate=false`).
     * Runs in O(w*h) regardless of kernel radius.
     */
    private fun boxMorph(src: BooleanArray, w: Int, h: Int, radius: Int, dilate: Boolean): BooleanArray {
        val tmp = BooleanArray(w * h)
        // Horizontal pass
        for (y in 0 until h) {
            val rowOff = y * w
            var count = 0
            val winInit = min(w - 1, radius)
            for (x in 0..winInit) {
                if (src[rowOff + x] == dilate) count++
            }
            for (x in 0 until w) {
                tmp[rowOff + x] = if (dilate) count > 0 else count == 0
                val outX = x - radius
                if (outX >= 0 && src[rowOff + outX] == dilate) count--
                val inX = x + radius + 1
                if (inX < w && src[rowOff + inX] == dilate) count++
            }
        }
        // Vertical pass
        val dst = BooleanArray(w * h)
        for (x in 0 until w) {
            var count = 0
            val winInit = min(h - 1, radius)
            for (y in 0..winInit) {
                if (tmp[y * w + x] == dilate) count++
            }
            for (y in 0 until h) {
                dst[y * w + x] = if (dilate) count > 0 else count == 0
                val outY = y - radius
                if (outY >= 0 && tmp[outY * w + x] == dilate) count--
                val inY = y + radius + 1
                if (inY < h && tmp[inY * w + x] == dilate) count++
            }
        }
        return dst
    }

    fun analyzeCatchCard(argb: IntArray?, w: Int, h: Int): CatchCardReading {
        if (argb == null || argb.size < w * h || h < 70 || w < 140) {
            return CatchCardReading(false)
        }

        // Downscale by 2x when scanning a large auto-scan viewport (fast ~2 ms on phone!)
        val scale = if (w > 900 || h > 500) 2 else 1
        val sw = w / scale
        val sh = h / scale
        val sn = sw * sh
        val subArgb = if (scale == 1) argb else IntArray(sn).also { arr ->
            for (y in 0 until sh) {
                val srcRow = (y * scale) * w
                val dstRow = y * sw
                for (x in 0 until sw) {
                    arr[dstRow + x] = argb[srcRow + x * scale]
                }
            }
        }

        val hArr = ByteArray(sn)
        val sArr = ByteArray(sn)
        val vArr = ByteArray(sn)
        ColorUtils.argbToHsv(subArgb, hArr, sArr, vArr)

        val tanMask = BooleanArray(sn)
        val whiteMask = BooleanArray(sn)
        for (i in 0 until sn) {
            val hv = hArr[i].toInt() and 0xFF
            val sv = sArr[i].toInt() and 0xFF
            val vv = vArr[i].toInt() and 0xFF
            tanMask[i] = hv in 14..26 && sv in 52..148 && vv >= 190
            whiteMask[i] = sv <= 28 && vv >= 232
        }

        val kRad = max(3, min(12, (min(sh, sw) * 0.03f).toInt()))
        val dilated = boxMorph(tanMask, sw, sh, kRad, dilate = true)
        val closed = boxMorph(dilated, sw, sh, kRad, dilate = false)

        // Find largest connected component in `closed`
        val visited = BooleanArray(sn)
        val queue = IntArray(sn)
        var bestArea = 0
        var bx1 = 0
        var by1 = 0
        var bx2 = 0
        var by2 = 0

        for (y in 0 until sh) {
            for (x in 0 until sw) {
                val startIdx = y * sw + x
                if (!closed[startIdx] || visited[startIdx]) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var area = 0

                while (head < tail) {
                    val cur = queue[head++]
                    val cy = cur / sw
                    val cx = cur % sw
                    area++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    if (cx > 0) {
                        val ni = cur - 1
                        if (closed[ni] && !visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                    }
                    if (cx + 1 < sw) {
                        val ni = cur + 1
                        if (closed[ni] && !visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                    }
                    if (cy > 0) {
                        val ni = cur - sw
                        if (closed[ni] && !visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                    }
                    if (cy + 1 < sh) {
                        val ni = cur + sw
                        if (closed[ni] && !visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                    }
                }

                if (area > bestArea) {
                    bestArea = area
                    bx1 = minX
                    by1 = minY
                    bx2 = maxX + 1
                    by2 = maxY + 1
                }
            }
        }

        if (bestArea == 0) return CatchCardReading(false)

        val scw = bx2 - bx1
        val sch = by2 - by1
        val cw = scw * scale
        val ch = sch * scale
        if (cw < 130 || ch < 65) return CatchCardReading(false)

        val aspect = cw.toFloat() / max(1, ch).toFloat()
        if (aspect < 1.15f || aspect > 3.40f) return CatchCardReading(false)

        var tanHits = 0
        var whiteHits = 0
        val boxPixels = scw * sch
        for (y in by1 until by2) {
            val rowOff = y * sw
            for (x in bx1 until bx2) {
                val i = rowOff + x
                if (tanMask[i]) tanHits++
                if (whiteMask[i]) whiteHits++
            }
        }
        val boxTan = tanHits.toFloat() / boxPixels.toFloat()
        val boxWhite = whiteHits.toFloat() / boxPixels.toFloat()
        if (boxTan < 0.25f || boxWhite < 0.03f) return CatchCardReading(false)

        // Pad slightly so top plaque & drop shadow aren't clipped
        val origX = bx1 * scale
        val origY = by1 * scale
        val padX = max(6, (cw * 0.03f).toInt())
        val padTop = max(8, (ch * 0.09f).toInt())
        val padBot = max(6, (ch * 0.04f).toInt())

        val cx1 = max(0, origX - padX)
        val cy1 = max(0, origY - padTop)
        val cx2 = min(w, origX + cw + padX)
        val cy2 = min(h, origY + ch + padBot)
        val cropRect = IntRect(cx1, cy1, cx2 - cx1, cy2 - cy1)

        // Classify rarity pill inside top-left Polaroid region of the cropped card
        val (rarity, color) = classifyRarityPill(argb, w, cropRect)

        return CatchCardReading(
            isVisible = true,
            cropRect = cropRect,
            rarity = rarity,
            embedColor = color,
            tanRatio = boxTan,
            whiteRatio = boxWhite,
        )
    }

    private fun classifyRarityPill(fullArgb: IntArray, fullW: Int, card: IntRect): Pair<String, Int> {
        if (card.h < 60 || card.w < 120) return "Caught" to RARITY_COLORS.getValue("Caught")

        val py1 = card.y + (card.h * 0.22f).toInt()
        val py2 = card.y + (card.h * 0.44f).toInt()
        val px1 = card.x + (card.w * 0.06f).toInt()
        val px2 = card.x + (card.w * 0.31f).toInt()
        val pw = px2 - px1
        val ph = py2 - py1
        if (pw <= 4 || ph <= 4) return "Caught" to RARITY_COLORS.getValue("Caught")

        val pn = pw * ph
        val pillArgb = IntArray(pn)
        for (ry in 0 until ph) {
            System.arraycopy(fullArgb, (py1 + ry) * fullW + px1, pillArgb, ry * pw, pw)
        }
        val hArr = ByteArray(pn)
        val sArr = ByteArray(pn)
        val vArr = ByteArray(pn)
        ColorUtils.argbToHsv(pillArgb, hArr, sArr, vArr)

        val coloredH = ArrayList<Int>(256)
        val coloredS = ArrayList<Int>(256)
        val coloredV = ArrayList<Int>(256)
        var grayCount = 0

        for (i in 0 until pn) {
            val hv = hArr[i].toInt() and 0xFF
            val sv = sArr[i].toInt() and 0xFF
            val vv = vArr[i].toInt() and 0xFF

            val isTan = hv in 14..26 && sv <= 148 && vv >= 185
            val isWood = hv in 8..26 && sv >= 65 && vv < 195
            val isWhite = sv <= 35 && vv >= 210
            val isPaleSky = hv in 90..114 && sv <= 125 && vv >= 210
            if (isTan || isWood || isWhite || isPaleSky) continue

            if (sv >= 70 && vv >= 65) {
                coloredH.add(hv)
                coloredS.add(sv)
                coloredV.add(vv)
            } else if (sv <= 64 && vv in 75..180) {
                grayCount++
            }
        }

        if (coloredH.size >= 80) {
            coloredH.sort()
            coloredS.sort()
            coloredV.sort()
            val medH = coloredH[coloredH.size / 2]
            val medS = coloredS[coloredS.size / 2]
            val medV = coloredV[coloredV.size / 2]

            val rarity = when {
                medH in 48..90 -> "Uncommon"
                medH in 91..128 -> "Rare"
                medH in 129..158 -> "Epic"
                medH >= 159 || medH <= 8 -> "Mythic"
                medH in 12..34 && medS >= 165 && medV >= 195 -> "Legendary"
                else -> "Caught"
            }
            if (rarity != "Caught") {
                return rarity to (RARITY_COLORS[rarity] ?: 0x3B82F6)
            }
        }

        if (grayCount >= 120) {
            return "Common" to RARITY_COLORS.getValue("Common")
        }
        return "Caught" to RARITY_COLORS.getValue("Caught")
    }

    // -----------------------------------------------------------------------
    // 5. Predictive PD Reeling Controller (60-100 Hz tuned)
    // -----------------------------------------------------------------------

    class ReelController(
        var kdBar: Float = 0.14f,
        var kdFish: Float = 0.07f,
        var gravityBias: Float = 0.012f,
        var hysteresis: Float = 0.003f,
    ) {
        var barY: Float? = null
            private set
        var fishY: Float? = null
            private set
        var barVy: Float = 0f
            private set
        var fishVy: Float = 0f
            private set
        var lastHold: Boolean = false
            private set
        var lastScore: Float = 0f
            private set

        private var fishMissSec: Float = 0f
        private var barMissSec: Float = 0f

        fun reset() {
            barY = null
            fishY = null
            barVy = 0f
            fishVy = 0f
            lastHold = false
            lastScore = 0f
            fishMissSec = 0f
            barMissSec = 0f
        }

        fun update(newBarY: Float?, newFishY: Float?, dtRaw: Float): Boolean {
            val dt = dtRaw.coerceIn(0.003f, 0.12f)
            val alphaBar = 1f - exp(-dt / 0.018f)
            val alphaFish = 1f - exp(-dt / 0.022f)

            if (newBarY != null) {
                val prev = barY
                if (prev != null) {
                    val instVy = ((newBarY - prev) / dt).coerceIn(-6.5f, 6.5f)
                    barVy = (1f - alphaBar) * barVy + alphaBar * instVy
                }
                barY = newBarY
                barMissSec = 0f
            } else {
                barMissSec += dt
                barVy *= 0.85f
            }

            if (newFishY != null) {
                val prev = fishY
                if (prev != null) {
                    val instFvy = ((newFishY - prev) / dt).coerceIn(-6.5f, 6.5f)
                    fishVy = (1f - alphaFish) * fishVy + alphaFish * instFvy
                }
                fishY = newFishY
                fishMissSec = 0f
            } else {
                fishMissSec += dt
                fishVy *= 0.80f
            }

            val curBar = barY
            val curFish = fishY
            if (curBar == null || curFish == null) {
                lastScore = 0f
                return lastHold
            }
            if (barMissSec > 0.30f || fishMissSec > 0.30f) {
                lastHold = false
                lastScore = 0f
                return false
            }

            val err = abs(curBar - curFish)
            val effKd = kdBar * if (err > 0.14f) 0.80f else 1.0f

            val predBar = curBar + effKd * barVy
            val predFish = curFish + kdFish * fishVy
            var score = (predBar - predFish) + gravityBias

            if (curFish < 0.08f && curBar < 0.16f && barVy > -0.25f) {
                score = max(score, 0.05f)
            }
            if (curFish > 0.92f && curBar > 0.86f && barVy < 0.25f) {
                score = min(score, -0.05f)
            }

            lastScore = score
            if (lastHold) {
                if (score < -hysteresis) lastHold = false
            } else {
                if (score > hysteresis) lastHold = true
            }
            return lastHold
        }
    }
}
