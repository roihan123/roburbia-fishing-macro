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
 * How press-and-hold stays seamless without dropping:
 *  - pressAt(x, y) dispatches a 45ms stroke with willContinue=true.
 *  - On completion, if wantHold is still true, continueStroke(..., willContinue=true) keeps
 *    the finger continuously down with zero lift gap.
 *  - When release() is called, the in-flight chunk finishes and lifts via willContinue=false.
 */
class MacroAccessibilityService : AccessibilityService() {

    companion object {
        private const val ROBLOX_PACKAGE = "com.roblox.client"
        private const val CHUNK_MS = 45L

        @Volatile
        var instance: MacroAccessibilityService? = null
            private set

        @Volatile
        private var currentForegroundPkg: String = ""

        fun isRobloxForeground(): Boolean {
            val svc = instance ?: return false
            // Fast path from last window state event
            if (currentForegroundPkg == ROBLOX_PACKAGE) return true
            // Fallback: inspect active window root package directly
            val rootPkg = runCatching { svc.rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (rootPkg == ROBLOX_PACKAGE) {
                currentForegroundPkg = ROBLOX_PACKAGE
                return true
            }
            return false
        }

        /**
         * Stable TouchController wrapper that delegates dynamically to the live service instance.
         */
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

    @Volatile
    private var wantHold = false
    @Volatile
    private var strokeInFlight = false
    private var holdX = 0f
    private var holdY = 0f
    private var activeStroke: GestureDescription.StrokeDescription? = null

    val isCurrentlyHolding: Boolean
        get() = wantHold || strokeInFlight

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MacroRepository.setAccessibilityConnected(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            // Ignore our own overlay window & transient system UI sheets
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
            if (!strokeInFlight) {
                strokeInFlight = true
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
        synchronized(gestureLock) {
            wantHold = false
        }
        val dur = holdMs.coerceIn(30L, 250L)
        mainHandler.post {
            val stroke = GestureDescription.StrokeDescription(pointPath(x, y), 0L, dur, false)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            runCatching { dispatchGesture(gesture, null, null) }
        }
    }

    private fun startHoldStroke() {
        val (x, y, stillWant) = synchronized(gestureLock) {
            Triple(holdX, holdY, wantHold)
        }
        if (!stillWant) {
            synchronized(gestureLock) {
                strokeInFlight = false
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
            synchronized(gestureLock) {
                strokeInFlight = false
                activeStroke = null
            }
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
                synchronized(gestureLock) { strokeInFlight = false }
                return
            }

            if (keepHolding) {
                val next = runCatching {
                    prev.continueStroke(pointPath(x, y), 0L, CHUNK_MS, true)
                }.getOrNull()
                if (next == null) {
                    synchronized(gestureLock) {
                        strokeInFlight = false
                        activeStroke = null
                    }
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
                if (!ok) {
                    synchronized(gestureLock) {
                        strokeInFlight = false
                        activeStroke = null
                    }
                }
            } else {
                // Cleanly lift the finger with a short terminating stroke
                val endStroke = runCatching {
                    prev.continueStroke(pointPath(x, y), 0L, 10L, false)
                }.getOrNull()
                synchronized(gestureLock) { activeStroke = null }
                if (endStroke != null) {
                    runCatching {
                        dispatchGesture(
                            GestureDescription.Builder().addStroke(endStroke).build(),
                            liftCallback,
                            mainHandler,
                        )
                    }.onFailure {
                        synchronized(gestureLock) { strokeInFlight = false }
                    }
                } else {
                    synchronized(gestureLock) { strokeInFlight = false }
                }
            }
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            synchronized(gestureLock) {
                strokeInFlight = false
                activeStroke = null
            }
        }
    }

    private val liftCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            synchronized(gestureLock) {
                strokeInFlight = false
                activeStroke = null
            }
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            synchronized(gestureLock) {
                strokeInFlight = false
                activeStroke = null
            }
        }
    }
}
