package com.roihan123.roburbiamacro.engine

import com.roihan123.roburbiamacro.model.InputBackend
import com.roihan123.roburbiamacro.model.IntRect
import com.roihan123.roburbiamacro.model.MacroConfig
import com.roihan123.roburbiamacro.model.MacroSnapshot
import com.roihan123.roburbiamacro.telemetry.TelemetryManager
import com.roihan123.roburbiamacro.vision.CollageBuilder
import com.roihan123.roburbiamacro.vision.VisionEngine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * 6-state AFK fishing macro engine for Roblox Mobile (Roburbia):
 *   CASTING -> WAITING_BITE -> HOOKING -> WAIT_MINIGAME -> REELING -> POST_CATCH
 *
 * All touch interactions (hold to cast, tap to hook, hold to reel) operate on the
 * calibrated circular Action Button center. Uses adaptive capture cadence:
 *  - ~14 Hz during WAITING_BITE (keeps phone cool & battery-friendly)
 *  - ~50-60 Hz during CASTING and REELING (fast cast release & tight PD fish tracking)
 */
class FishingMacroEngine(
    private val grabber: FrameGrabber,
    private val touchProvider: (InputBackend) -> TouchController,
    private val isRobloxFocused: () -> Boolean,
    val telemetry: TelemetryManager,
    private val onSnapshot: (MacroSnapshot) -> Unit,
) {
    private val cfgLock = Any()
    @Volatile
    private var config: MacroConfig = MacroConfig()

    private val running = AtomicBoolean(false)
    private val shutdown = AtomicBoolean(false)

    private val tracker = VisionEngine.BarTrackerState()
    private val controller = VisionEngine.ReelController()

    @Volatile private var state = "PAUSED"
    @Volatile private var detail = "Calibrate Action Button & Fish Bar, then tap Play."
    @Volatile private var buttonLabel = "NONE"
    @Volatile private var casts = 0
    @Volatile private var hooks = 0
    @Volatile private var catches = 0
    @Volatile private var misses = 0
    @Volatile private var fps = 0f

    private var lastSnapshotPushMs = 0L
    private var workerThread: Thread? = null

    fun startWorker() {
        if (workerThread?.isAlive == true) return
        shutdown.set(false)
        workerThread = Thread(::runLoop, "FishingMacroEngine").apply {
            priority = Thread.MAX_PRIORITY - 1
            isDaemon = true
            start()
        }
    }

    fun updateConfig(newCfg: MacroConfig) {
        synchronized(cfgLock) {
            config = newCfg
            // Slightly stronger PD braking under AccessibilityService latency if user left default 0.14
            val effKd = if (newCfg.inputBackend == InputBackend.ACCESSIBILITY && newCfg.kdBar <= 0.145f) {
                newCfg.kdBar + 0.025f
            } else {
                newCfg.kdBar
            }
            controller.kdBar = effKd
            controller.kdFish = newCfg.kdFish
            controller.gravityBias = newCfg.gravityBias
        }
        telemetry.configure(
            webhookUrl = newCfg.discordWebhookUrl,
            sendCatches = newCfg.discordSendCatches,
            sendHourly = newCfg.discordHourlySummary,
            sendDisconnect = newCfg.discordDisconnectAlert,
            saveLocalPhotos = newCfg.saveLocalPhotos,
            maxLocalPhotos = newCfg.maxLocalPhotos,
            accentHex = newCfg.accentHex,
        )
    }

    fun startMacro(): Pair<Boolean, String> {
        val cfg = synchronized(cfgLock) { config }
        if (!cfg.isCalibrated) {
            return false to "Calibrate Action Button & Fish Water Bar first."
        }
        val touch = activeTouch(cfg)
        if (!touch.isReady) {
            return false to "${touch.modeName} is not enabled yet."
        }
        running.set(true)
        telemetry.markSessionRunning(true)
        pushSnapshot(force = true)
        return true to "Macro started (${touch.modeName})."
    }

    fun stopMacro() {
        running.set(false)
        telemetry.markSessionRunning(false)
        releaseAllInputs()
        setStatus("PAUSED", "Macro paused.")
        pushSnapshot(force = true)
    }

    fun toggleMacro(): Pair<Boolean, String> =
        if (running.get()) {
            stopMacro()
            false to "Macro paused."
        } else {
            startMacro()
        }

    fun resetStats() {
        casts = 0
        hooks = 0
        catches = 0
        misses = 0
        telemetry.resetSession()
        pushSnapshot(force = true)
    }

    fun shutdown() {
        running.set(false)
        shutdown.set(true)
        telemetry.markSessionRunning(false)
        releaseAllInputs()
        workerThread?.interrupt()
        try { workerThread?.join(1200) } catch (_: InterruptedException) {}
        telemetry.shutdown()
    }

    private fun activeTouch(cfg: MacroConfig): TouchController {
        val preferred = touchProvider(cfg.inputBackend)
        if (preferred.isReady) return preferred
        return touchProvider(InputBackend.ACCESSIBILITY)
    }

    private fun releaseAllInputs() {
        runCatching { touchProvider(InputBackend.ACCESSIBILITY).forceRelease() }
        runCatching { touchProvider(InputBackend.SHIZUKU).forceRelease() }
    }

    private fun canAct(cfg: MacroConfig): Boolean {
        if (shutdown.get() || !running.get()) return false
        if (cfg.requireRobloxFocus && !isRobloxFocused()) return false
        return true
    }

    private fun setStatus(st: String, det: String, btn: String? = null) {
        state = st
        detail = det
        if (btn != null) buttonLabel = btn
        pushSnapshot(force = false)
    }

    private fun pushSnapshot(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastSnapshotPushMs) < 120L) return
        lastSnapshotPushMs = now
        val cfg = synchronized(cfgLock) { config }
        val touch = activeTouch(cfg)
        onSnapshot(
            MacroSnapshot(
                state = state,
                detail = detail,
                buttonLabel = buttonLabel,
                running = running.get(),
                holdingTouch = touch.isHolding,
                activeBackend = touch.modeName,
                casts = casts,
                hooks = hooks,
                catches = catches,
                misses = misses,
                hourlyRate = telemetry.getHourlyRate(),
                fps = fps,
                telemetryStatus = telemetry.lastStatus,
            )
        )
    }

    private fun resolveCatchCardRect(cfg: MacroConfig): IntRect? {
        if (cfg.catchCardRect != null) return cfg.catchCardRect
        val sw = grabber.screenWidth
        val sh = grabber.screenHeight
        if (sw < 320 || sh < 240) return null
        // Starts at y=12% so top Clock-Out pill on mobile never merges into the catch card
        return IntRect(
            x = (sw * 0.16f).toInt(),
            y = (sh * 0.12f).toInt(),
            w = (sw * 0.68f).toInt(),
            h = (sh * 0.50f).toInt(),
        )
    }

    private fun sleepInterruptible(ms: Long, cfg: MacroConfig): Boolean {
        val end = System.nanoTime() + max(0L, ms) * 1_000_000L
        while (System.nanoTime() < end) {
            if (!canAct(cfg)) return false
            val remMs = (end - System.nanoTime()) / 1_000_000L
            try {
                Thread.sleep(minOf(25L, max(1L, remMs)))
            } catch (_: InterruptedException) {
                return false
            }
        }
        return true
    }

    private fun performCast(cfg: MacroConfig, touch: TouchController): String {
        val btnRect = cfg.buttonRect ?: return "interrupted"
        val castRect = cfg.castBarRect
        val cx = btnRect.centerX
        val cy = btnRect.centerY
        var barSeen = false

        if (castRect != null) {
            setStatus("CASTING", "Charging to ${(cfg.castTargetPct * 100).toInt()}%...")
            touch.pressAt(cx, cy)
            val tStart = System.nanoTime()
            val maxHoldSec = max(2.8f, cfg.castHoldSec + 1.2f)
            var peakFill = 0f
            var lastRiseNs = tStart

            try {
                while (true) {
                    if (!canAct(cfg)) return "interrupted"
                    val now = System.nanoTime()
                    val elapsed = (now - tStart) / 1e9f

                    val grabbed = grabber.grabRect(castRect)
                    val castR = if (grabbed != null) {
                        VisionEngine.analyzeCastBar(grabbed.first, grabbed.second.first, grabbed.second.second)
                    } else {
                        VisionEngine.CastBarReading(false, 0f)
                    }

                    if (castR.isVisible) {
                        barSeen = true
                        if (castR.fillRatio > peakFill + 0.008f) {
                            peakFill = castR.fillRatio
                            lastRiseNs = now
                        }
                        setStatus(
                            "CASTING",
                            "Power ${(castR.fillRatio * 100).toInt()}% / ${(cfg.castTargetPct * 100).toInt()}%"
                        )

                        if (castR.fillRatio >= cfg.castTargetPct) {
                            touch.release()
                            setStatus("CASTING", "Thrown at ${(castR.fillRatio * 100).toInt()}% power")
                            break
                        }
                        if (peakFill >= 0.45f && castR.fillRatio <= peakFill - 0.04f) {
                            touch.release()
                            setStatus("CASTING", "Thrown at peak ${(peakFill * 100).toInt()}% power")
                            break
                        }
                        if (peakFill >= 0.84f && (now - lastRiseNs) / 1e9f >= 0.14f) {
                            touch.release()
                            setStatus("CASTING", "Thrown at max ${(peakFill * 100).toInt()}% power")
                            break
                        }
                    } else {
                        if (!barSeen && elapsed >= 0.70f) {
                            touch.release()
                            setStatus("CASTING", "Cast bar didn't appear — retrying")
                            return "retry"
                        }
                        if (barSeen && elapsed >= 0.30f) {
                            touch.release()
                            break
                        }
                    }

                    if (elapsed >= maxHoldSec) {
                        touch.release()
                        if (!barSeen) return "retry"
                        break
                    }
                    Thread.sleep(16L)
                }
            } finally {
                touch.release()
            }
        } else {
            setStatus("CASTING", "Holding cast (%.2fs)...".format(cfg.castHoldSec))
            touch.pressAt(cx, cy)
            try {
                if (!sleepInterruptible((cfg.castHoldSec * 1000).toLong(), cfg)) return "interrupted"
            } finally {
                touch.release()
            }
        }

        // Verify throw landed (button flips from CAST -> REEL_IN or HOOK)
        val verifyEnd = System.nanoTime() + 950_000_000L
        var reelInStreak = 0
        var stillCastStreak = 0
        while (System.nanoTime() < verifyEnd) {
            if (!canAct(cfg)) return "interrupted"
            val g = grabber.grabRect(btnRect)
            val br = if (g != null) {
                VisionEngine.analyzeActionButton(g.first, g.second.first, g.second.second, barActive = false)
            } else {
                VisionEngine.ButtonReading("NONE", false, false, false, false, 0f, 0f)
            }
            buttonLabel = br.label
            if (br.isReelIn || br.isHook) {
                reelInStreak++
                stillCastStreak = 0
                if (reelInStreak >= 2) return "thrown"
            } else if (br.isCast) {
                stillCastStreak++
                reelInStreak = 0
            }
            Thread.sleep(30L)
        }

        if (stillCastStreak >= 8) {
            setStatus("CASTING", "Still CAST — retrying throw")
            return "retry"
        }
        return "thrown"
    }

    private fun runLoop() {
        var phase = "CASTING"
        var phaseStartNs = System.nanoTime()
        var lastFrameNs = System.nanoTime()
        var hookStreak = 0
        var castInWaitStreak = 0
        var lastReelFrameSeq = -1L
        var missingWaterFrames = 0
        var missingActiveFrames = 0
        var retryHookSent = false
        var waitTick = 0
        var wasUnfocused = false
        var consecutiveCastRetries = 0

        var expectCatchCard = false
        var lastReelDuration = 0f
        var hudMissingSinceNs: Long? = null
        var disconnectAlertSent = false

        try {
            while (!shutdown.get()) {
                val cfg = synchronized(cfgLock) { config }

                // --- PAUSED ---
                if (!running.get()) {
                    releaseAllInputs()
                    phase = "CASTING"
                    hookStreak = 0
                    castInWaitStreak = 0
                    missingWaterFrames = 0
                    missingActiveFrames = 0
                    wasUnfocused = false
                    consecutiveCastRetries = 0
                    expectCatchCard = false
                    hudMissingSinceNs = null
                    disconnectAlertSent = false

                    // Lightweight live button label peek while paused
                    cfg.buttonRect?.let { br ->
                        grabber.grabRect(br)?.let { (px, dim) ->
                            buttonLabel = VisionEngine.analyzeActionButton(px, dim.first, dim.second).label
                        }
                    }
                    pushSnapshot(force = false)
                    Thread.sleep(180L)
                    continue
                }

                val btnRect = cfg.buttonRect
                val barRect = cfg.barRect
                if (btnRect == null || barRect == null) {
                    stopMacro()
                    setStatus("PAUSED", "Calibrate Action Button & Fish Bar first.")
                    continue
                }

                val touch = activeTouch(cfg)
                if (!touch.isReady) {
                    stopMacro()
                    setStatus("PAUSED", "${touch.modeName} disconnected — re-enable in Settings.")
                    continue
                }

                telemetry.tickHourlyCheck()

                // --- ROBLOX FOCUS SAFETY GUARD ---
                if (cfg.requireRobloxFocus && !isRobloxFocused()) {
                    if (touch.isHolding) touch.forceRelease()
                    wasUnfocused = true
                    hudMissingSinceNs = null
                    setStatus("WAIT_FOCUS", "Paused safely — switch back to Roblox.")
                    Thread.sleep(150L)
                    continue
                }

                if (wasUnfocused) {
                    wasUnfocused = false
                    setStatus("WAIT_FOCUS", "Roblox active — resuming...")
                    if (!sleepInterruptible(350L, cfg)) continue
                }

                // --- STATE MACHINE ---
                when (phase) {
                    "CASTING" -> {
                        val barG = grabber.grabRect(barRect)
                        val barR = if (barG != null) {
                            VisionEngine.analyzeFishingBar(barG.first, barG.second.first, barG.second.second, tracker)
                        } else VisionEngine.BarReading(false, 0f, false, false)

                        val btnG = grabber.grabRect(btnRect)
                        val btnR = if (btnG != null) {
                            VisionEngine.analyzeActionButton(btnG.first, btnG.second.first, btnG.second.second, barActive = barR.panelActive)
                        } else VisionEngine.ButtonReading("NONE", false, false, false, false, 0f, 0f)
                        buttonLabel = btnR.label

                        // Disconnect / missing HUD watchdog (90s)
                        if (btnR.label == "NONE" && !barR.panelActive) {
                            val nowNs = System.nanoTime()
                            val since = hudMissingSinceNs ?: nowNs.also { hudMissingSinceNs = it }
                            val stalledSec = ((nowNs - since) / 1e9).toInt()
                            if (!disconnectAlertSent && stalledSec >= 90) {
                                disconnectAlertSent = true
                                val full = grabber.grabFullFrame()
                                val jpeg = full?.let { (px, dim) ->
                                    CollageBuilder.encodeArgbToJpeg(px, dim.first, dim.second, maxWidth = 960, quality = 80)
                                }
                                telemetry.recordDisconnectAlert(jpeg, stalledSec)
                            }
                        } else {
                            hudMissingSinceNs = null
                            disconnectAlertSent = false
                        }

                        if (barR.canEnterReeling) {
                            tracker.reset()
                            controller.reset()
                            missingWaterFrames = 0
                            missingActiveFrames = 0
                            lastReelFrameSeq = -1L
                            lastFrameNs = System.nanoTime()
                            phase = "REELING"
                            phaseStartNs = lastFrameNs
                            continue
                        }
                        if (btnR.isHook) {
                            phase = "HOOKING"
                            phaseStartNs = System.nanoTime()
                            continue
                        }
                        if (btnR.isReelIn) {
                            Thread.sleep(35L)
                            val g2 = grabber.grabRect(btnRect)
                            val r2 = g2?.let { VisionEngine.analyzeActionButton(it.first, it.second.first, it.second.second) }
                            if (r2?.isReelIn == true) {
                                hookStreak = 0
                                castInWaitStreak = 0
                                waitTick = 0
                                phase = "WAITING_BITE"
                                phaseStartNs = System.nanoTime()
                                continue
                            }
                        }
                        if (!btnR.isCast) {
                            setStatus("CASTING", "Waiting for CAST button (saw ${btnR.label})...")
                            if (!sleepInterruptible(120L, cfg)) continue
                            continue
                        }

                        val res = performCast(cfg, touch)
                        if (res == "interrupted") continue
                        if (res == "retry") {
                            consecutiveCastRetries++
                            val waitMs = if (consecutiveCastRetries <= 2) 400L else 850L
                            if (!sleepInterruptible(waitMs, cfg)) continue
                            phaseStartNs = System.nanoTime()
                            continue
                        }

                        consecutiveCastRetries = 0
                        casts++
                        telemetry.recordCast()
                        hookStreak = 0
                        castInWaitStreak = 0
                        waitTick = 0
                        phase = "WAITING_BITE"
                        phaseStartNs = System.nanoTime()
                    }

                    "WAITING_BITE" -> {
                        val t0 = System.nanoTime()
                        val btnG = grabber.grabRect(btnRect)
                        val btnR = if (btnG != null) {
                            VisionEngine.analyzeActionButton(btnG.first, btnG.second.first, btnG.second.second)
                        } else VisionEngine.ButtonReading("NONE", false, false, false, false, 0f, 0f)
                        buttonLabel = btnR.label

                        waitTick++
                        var barR: VisionEngine.BarReading? = null
                        if (waitTick % 4 == 0) {
                            val barG = grabber.grabRect(barRect)
                            if (barG != null) {
                                barR = VisionEngine.analyzeFishingBar(barG.first, barG.second.first, barG.second.second, tracker)
                            }
                        }

                        if (btnR.label != "NONE") {
                            hudMissingSinceNs = null
                            disconnectAlertSent = false
                        }

                        if (barR?.canEnterReeling == true) {
                            tracker.reset()
                            controller.reset()
                            missingWaterFrames = 0
                            missingActiveFrames = 0
                            lastReelFrameSeq = -1L
                            lastFrameNs = System.nanoTime()
                            phase = "REELING"
                            phaseStartNs = lastFrameNs
                            continue
                        }

                        if (btnR.isHook) {
                            hookStreak++
                            castInWaitStreak = 0
                            if (hookStreak >= 2) {
                                phase = "HOOKING"
                                phaseStartNs = System.nanoTime()
                                continue
                            }
                        } else {
                            hookStreak = 0
                        }

                        val elapsed = (System.nanoTime() - phaseStartNs) / 1e9f
                        if (btnR.isCast && elapsed >= 0.75f) {
                            castInWaitStreak++
                            if (castInWaitStreak >= 8) {
                                setStatus("CASTING", "Button shows CAST — casting again")
                                phase = "CASTING"
                                phaseStartNs = System.nanoTime()
                                continue
                            }
                        } else {
                            castInWaitStreak = 0
                        }

                        setStatus(
                            "WAITING_BITE",
                            "Waiting for HOOK! (%.1fs / %.0fs) • %s".format(elapsed, cfg.biteTimeoutSec, btnR.label),
                        )

                        if (elapsed >= cfg.biteTimeoutSec) {
                            setStatus("CASTING", "Bite timeout — resetting line...")
                            if (btnR.isReelIn) {
                                touch.tapAt(btnRect.centerX, btnRect.centerY, holdMs = 70L)
                                sleepInterruptible(850L, cfg)
                            }
                            phase = "CASTING"
                            phaseStartNs = System.nanoTime()
                            continue
                        }

                        // Battery-friendly ~15 Hz polling during idle wait
                        val spentMs = (System.nanoTime() - t0) / 1_000_000L
                        val sleepMs = 60L - spentMs
                        if (sleepMs > 0) Thread.sleep(sleepMs)
                    }

                    "HOOKING" -> {
                        setStatus("HOOKING", "HOOK! Tapping button...")
                        touch.tapAt(btnRect.centerX, btnRect.centerY, holdMs = 70L)
                        hooks++
                        telemetry.recordHook()
                        retryHookSent = false
                        castInWaitStreak = 0
                        phase = "WAIT_MINIGAME"
                        phaseStartNs = System.nanoTime()
                    }

                    "WAIT_MINIGAME" -> {
                        val t0 = System.nanoTime()
                        val barG = grabber.grabRect(barRect)
                        val barR = if (barG != null) {
                            VisionEngine.analyzeFishingBar(barG.first, barG.second.first, barG.second.second, tracker)
                        } else VisionEngine.BarReading(false, 0f, false, false)

                        val btnG = grabber.grabRect(btnRect)
                        val btnR = if (btnG != null) {
                            VisionEngine.analyzeActionButton(btnG.first, btnG.second.first, btnG.second.second, barActive = barR.panelActive)
                        } else VisionEngine.ButtonReading("NONE", false, false, false, false, 0f, 0f)
                        buttonLabel = btnR.label

                        if (barR.canEnterReeling) {
                            tracker.reset()
                            controller.reset()
                            missingWaterFrames = 0
                            missingActiveFrames = 0
                            lastReelFrameSeq = -1L
                            lastFrameNs = System.nanoTime()
                            phase = "REELING"
                            phaseStartNs = lastFrameNs
                            continue
                        }

                        val elapsed = (System.nanoTime() - phaseStartNs) / 1e9f
                        setStatus("WAIT_MINIGAME", "Hooked — waiting for FISH ON! (%.2fs)".format(elapsed))

                        if (!retryHookSent && elapsed >= 0.30f && btnR.isHook) {
                            retryHookSent = true
                            touch.tapAt(btnRect.centerX, btnRect.centerY, holdMs = 70L)
                        }
                        if (elapsed >= 0.65f && btnR.isCast) {
                            castInWaitStreak++
                            if (castInWaitStreak >= 6) {
                                phase = "CASTING"
                                phaseStartNs = System.nanoTime()
                                continue
                            }
                        } else {
                            castInWaitStreak = 0
                        }
                        if (elapsed >= 4.0f) {
                            expectCatchCard = false
                            phase = "POST_CATCH"
                            phaseStartNs = System.nanoTime()
                            continue
                        }

                        val spentMs = (System.nanoTime() - t0) / 1_000_000L
                        if (spentMs < 20L) Thread.sleep(20L - spentMs)
                    }

                    "REELING" -> {
                        val t0 = System.nanoTime()
                        val curSeq = grabber.frameSequence
                        if (curSeq > 0L && curSeq == lastReelFrameSeq) {
                            // Wait briefly for a genuinely new MediaProjection frame so PD velocity dt is accurate
                            Thread.sleep(5L)
                            continue
                        }
                        lastReelFrameSeq = curSeq

                        val dt = max(0.004f, (t0 - lastFrameNs) / 1e9f)
                        lastFrameNs = t0

                        val barG = grabber.grabRect(barRect)
                        val barR = if (barG != null) {
                            VisionEngine.analyzeFishingBar(barG.first, barG.second.first, barG.second.second, tracker)
                        } else VisionEngine.BarReading(false, 0f, false, false)

                        if (!barR.isVisible) {
                            missingWaterFrames++
                            missingActiveFrames++
                            touch.release()
                            setStatus("REELING", "NO-WATER ($missingWaterFrames)", btn = "REEL")
                        } else {
                            missingWaterFrames = 0
                            if (!barR.panelActive) {
                                missingActiveFrames++
                            } else {
                                missingActiveFrames = 0
                            }
                            hudMissingSinceNs = null
                            disconnectAlertSent = false

                            // Let ReelController gracefully bridge 1-2 frame cap flickers without dropping touch
                            val shouldHold = controller.update(barR.barCenter, barR.fishY, dt)
                            if (shouldHold && missingActiveFrames < 4) {
                                touch.pressAt(btnRect.centerX, btnRect.centerY)
                            } else {
                                touch.release()
                            }

                            val instFps = 1f / dt
                            fps = if (fps > 0f) 0.85f * fps + 0.15f * instFps else instFps
                            val act = if (shouldHold) "▲" else "▼"
                            val fStr = barR.fishY?.let { "${(it * 100).toInt()}" } ?: "--"
                            val bStr = barR.barCenter?.let { "${(it * 100).toInt()}" } ?: "--"
                            setStatus("REELING", "$act f$fStr b$bStr", btn = "REEL")
                        }

                        if (missingWaterFrames >= 10 || missingActiveFrames >= 24) {
                            releaseAllInputs()
                            lastReelDuration = max(0.2f, (System.nanoTime() - phaseStartNs) / 1e9f)
                            expectCatchCard = true
                            phase = "POST_CATCH"
                            phaseStartNs = System.nanoTime()
                            continue
                        }
                        if ((System.nanoTime() - phaseStartNs) / 1e9f >= 90f) {
                            releaseAllInputs()
                            expectCatchCard = false
                            phase = "POST_CATCH"
                            phaseStartNs = System.nanoTime()
                            continue
                        }

                        val targetPeriodMs = 12L
                        val spentMs = (System.nanoTime() - t0) / 1_000_000L
                        if (spentMs < targetPeriodMs) Thread.sleep(targetPeriodMs - spentMs)
                    }

                    "POST_CATCH" -> {
                        releaseAllInputs()
                        val waitTotalMs = (max(cfg.postCatchDelaySec, if (expectCatchCard) 1.8f else cfg.postCatchDelaySec) * 1000).toLong()
                        val endNs = phaseStartNs + waitTotalMs * 1_000_000L
                        var cardCaptured = false
                        var cardStreak = 0
                        var interrupted = false

                        while (System.nanoTime() < endNs) {
                            if (!canAct(cfg)) {
                                interrupted = true
                                break
                            }
                            if (expectCatchCard && !cardCaptured) {
                                val scanRect = resolveCatchCardRect(cfg)
                                val raw = scanRect?.let { grabber.grabRect(it) }
                                if (raw != null) {
                                    val cardR = VisionEngine.analyzeCatchCard(raw.first, raw.second.first, raw.second.second)
                                    if (cardR.isVisible) {
                                        cardStreak++
                                        if (cardStreak >= 2) {
                                            // Wait for pop-in animation to finish before final sharp capture
                                            if (!sleepInterruptible(350L, cfg)) {
                                                interrupted = true
                                                break
                                            }
                                            val sharp = grabber.grabRect(scanRect)
                                            val sharpR = sharp?.let {
                                                VisionEngine.analyzeCatchCard(it.first, it.second.first, it.second.second)
                                            }
                                            val finalR = if (sharpR?.isVisible == true) sharpR else cardR
                                            val finalPixels = if (sharpR?.isVisible == true) sharp!! else raw
                                            val jpeg = CollageBuilder.encodeArgbToJpeg(
                                                argb = finalPixels.first,
                                                w = finalPixels.second.first,
                                                h = finalPixels.second.second,
                                                crop = finalR.cropRect,
                                                maxWidth = 880,
                                                quality = 88,
                                            )
                                            catches++
                                            telemetry.recordCatch(
                                                jpegBytes = jpeg,
                                                rarity = finalR.rarity,
                                                embedColor = finalR.embedColor,
                                                reelSec = lastReelDuration,
                                            )
                                            cardCaptured = true
                                            setStatus("POST_CATCH", "Caught (${finalR.rarity})! Preparing next cast...")
                                        }
                                    } else {
                                        cardStreak = 0
                                    }
                                }
                            }
                            if (!cardCaptured) {
                                val rem = max(0f, (endNs - System.nanoTime()) / 1e9f)
                                setStatus("POST_CATCH", "Checking catch card... (%.1fs)".format(rem))
                            }
                            Thread.sleep(60L)
                        }

                        if (interrupted) continue
                        if (expectCatchCard && !cardCaptured) {
                            misses++
                            telemetry.recordMiss(lastReelDuration)
                        }
                        expectCatchCard = false
                        phase = "CASTING"
                        phaseStartNs = System.nanoTime()
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown
        } finally {
            releaseAllInputs()
        }
    }
}
