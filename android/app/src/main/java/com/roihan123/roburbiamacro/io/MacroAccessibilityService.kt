package com.roihan123.roburbiamacro.io

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.roihan123.roburbiamacro.engine.MacroRepository
import com.roihan123.roburbiamacro.engine.TouchController

/**
 * No-root, zero-setup touch controller & Roblox foreground detector using Android's
 * AccessibilityService API (API 26+ chained StrokeDescription with willContinue=true).
 *
 * Race-free gesture state machine:
 *  - Both tapAt() and pressAt()/release() share the same `gestureInFlight` guard so an
 *    in-flight HOOK! tap never collides with the first REELING hold stroke.
 *  - When liftCallback completes (or a gesture is cancelled) and `wantHold` already flipped
 *    back to true during rapid reeling, startHoldStroke() restarts immediately on the next tick.
 */
class MacroAccessibilityService : AccessibilityService() {

    companion object {
        private const val ROBLOX_PACKAGE = "com.roblox.client"
        private const val CHUNK_MS = 55L

        @Volatile
        var instance: MacroAccessibilityService? = null
            private set

        @Volatile
        private var currentForegroundPkg: String = ""

        fun isRobloxForeground(): Boolean {
            val svc = instance ?: return false
            if (currentForegroundPkg == ROBLOX_PACKAGE) return true
            val rootPkg = runCatching { svc.rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (rootPkg == ROBLOX_PACKAGE) {
                currentForegroundPkg = ROBLOX_PACKAGE
                return true
            }
            return false
        }

        val touchController: TouchController = object : TouchController {
            override val modeName: String get() = "Accessibility"
            override val isReady: Boolean get() = instance != null
            override val isHolding: Boolean get() = instance?.isCurrentlyHolding == true

            override fun pressAt(x: Float, y: Float) {
                instance?.pressAtInternal(x, y)
            }

            override fun release() {
                instance?.releaseInternal()
            }

            override fun tapAt(x: Float, y: Float, holdMs: Long) {
                instance?.tapAtInternal(x, y, holdMs)
            }

            override fun forceRelease() {
                instance?.forceReleaseInternal()
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureLock = Any()

    @Volatile private var wantHold = false
    @Volatile private var gestureInFlight = false
    private var holdX = 0f
    private var holdY = 0f
    private var activeStroke: GestureDescription.StrokeDescription? = null

    val isCurrentlyHolding: Boolean
        get() = wantHold || activeStroke != null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MacroRepository.setAccessibilityConnected(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            if (pkg == packageName || pkg == "com.android.systemui") return
            currentForegroundPkg = pkg
        }
    }

    override fun onInterrupt() {
        forceReleaseInternal()
    }

    override fun onDestroy() {
        forceReleaseInternal()
        instance = null
        MacroRepository.setAccessibilityConnected(false)
        super.onDestroy()
    }

    private fun pointPath(x: Float, y: Float): Path = Path().apply {
        moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f))
    }

    private fun pressAtInternal(x: Float, y: Float) {
        val shouldStart = synchronized(gestureLock) {
            holdX = x
            holdY = y
            wantHold = true
            if (!gestureInFlight) {
                gestureInFlight = true
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            mainHandler.post { startHoldStroke() }
        }
    }

    private fun releaseInternal() {
        synchronized(gestureLock) {
            wantHold = false
        }
    }

    private fun forceReleaseInternal() {
        synchronized(gestureLock) {
            wantHold = false
        }
    }

    private fun tapAtInternal(x: Float, y: Float, holdMs: Long) {
        val canTapNow = synchronized(gestureLock) {
            wantHold = false
            if (!gestureInFlight) {
                gestureInFlight = true
                true
            } else {
                false
            }
        }
        val dur = holdMs.coerceIn(35L, 250L)
        if (canTapNow) {
            mainHandler.post {
                val stroke = GestureDescription.StrokeDescription(pointPath(x, y), 0L, dur, false)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val ok = runCatching {
                    dispatchGesture(gesture, terminalCallback, mainHandler)
                }.getOrDefault(false)
                if (!ok) onGestureEnded()
            }
        } else {
            // Wait briefly for current hold to finish lifting, then fire tap
            mainHandler.postDelayed({
                val okToRun = synchronized(gestureLock) {
                    if (!gestureInFlight) {
                        gestureInFlight = true
                        true
                    } else false
                }
                if (okToRun) {
                    val stroke = GestureDescription.StrokeDescription(pointPath(x, y), 0L, dur, false)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    val ok = runCatching {
                        dispatchGesture(gesture, terminalCallback, mainHandler)
                    }.getOrDefault(false)
                    if (!ok) onGestureEnded()
                }
            }, 70L)
        }
    }

    private fun startHoldStroke() {
        val (x, y, stillWant) = synchronized(gestureLock) {
            Triple(holdX, holdY, wantHold)
        }
        if (!stillWant) {
            synchronized(gestureLock) {
                gestureInFlight = false
                activeStroke = null
            }
            return
        }

        val stroke = GestureDescription.StrokeDescription(pointPath(x, y), 0L, CHUNK_MS, true)
        synchronized(gestureLock) { activeStroke = stroke }
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = runCatching {
            dispatchGesture(gesture, continueCallback, mainHandler)
        }.getOrDefault(false)

        if (!dispatched) {
            onGestureEnded()
        }
    }

    private fun onGestureEnded() {
        val restartHold = synchronized(gestureLock) {
            activeStroke = null
            if (wantHold) {
                // Keep gestureInFlight=true and immediately re-engage hold (zero dropped transitions!)
                gestureInFlight = true
                true
            } else {
                gestureInFlight = false
                false
            }
        }
        if (restartHold) {
            mainHandler.post { startHoldStroke() }
        }
    }

    private val continueCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            val prev: GestureDescription.StrokeDescription?
            val keepHolding: Boolean
            val x: Float
            val y: Float
            synchronized(gestureLock) {
                prev = activeStroke
                keepHolding = wantHold
                x = holdX
                y = holdY
            }
            if (prev == null) {
                onGestureEnded()
                return
            }

            if (keepHolding) {
                val next = runCatching {
                    prev.continueStroke(pointPath(x, y), 0L, CHUNK_MS, true)
                }.getOrNull()
                if (next == null) {
                    onGestureEnded()
                    return
                }
                synchronized(gestureLock) { activeStroke = next }
                val ok = runCatching {
                    dispatchGesture(
                        GestureDescription.Builder().addStroke(next).build(),
                        this,
                        mainHandler,
                    )
                }.getOrDefault(false)
                if (!ok) onGestureEnded()
            } else {
                val endStroke = runCatching {
                    prev.continueStroke(pointPath(x, y), 0L, 10L, false)
                }.getOrNull()
                synchronized(gestureLock) { activeStroke = null }
                if (endStroke != null) {
                    val ok = runCatching {
                        dispatchGesture(
                            GestureDescription.Builder().addStroke(endStroke).build(),
                            terminalCallback,
                            mainHandler,
                        )
                    }.getOrDefault(false)
                    if (!ok) onGestureEnded()
                } else {
                    onGestureEnded()
                }
            }
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            onGestureEnded()
        }
    }

    private val terminalCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            onGestureEnded()
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            onGestureEnded()
        }
    }
}
