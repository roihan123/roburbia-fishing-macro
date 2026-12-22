package com.roihan123.roburbiamacro.io

import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.roihan123.roburbiamacro.shizuku.IShizukuInputService
import java.lang.reflect.Method
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService (runs under shell UID 2000, no root required)
 * providing true instantaneous MotionEvent.ACTION_DOWN / ACTION_UP injection
 * at 60+ Hz across Android 8-16 (supports both InputManager and Android 14+ InputManagerGlobal).
 */
class ShizukuInputService : IShizukuInputService.Stub() {

    private val lock = Any()
    private var inputManagerObj: Any? = null
    private var injectMethod: Method? = null
    private var isDown = false
    private var downTime = 0L
    private var lastX = 0f
    private var lastY = 0f

    init {
        resolveInputInjector()
    }

    private fun resolveInputInjector() {
        // Android 14+ (API 34+) moved injectInputEvent to android.hardware.input.InputManagerGlobal
        try {
            val globalCls = Class.forName("android.hardware.input.InputManagerGlobal")
            val inst = globalCls.getMethod("getInstance").invoke(null)
            val method = globalCls.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
            )
            inputManagerObj = inst
            injectMethod = method
            return
        } catch (_: Throwable) {
        }

        // Android 8-13 (API 26-33)
        try {
            val imCls = Class.forName("android.hardware.input.InputManager")
            val inst = imCls.getMethod("getInstance").invoke(null)
            val method = imCls.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
            )
            inputManagerObj = inst
            injectMethod = method
        } catch (_: Throwable) {
        }
    }

    private fun injectMotion(action: Int, x: Float, y: Float, eventDownTime: Long): Boolean {
        val mgr = inputManagerObj ?: return false
        val method = injectMethod ?: return false
        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(eventDownTime, now, action, x, y, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        return try {
            // INJECT_INPUT_EVENT_MODE_ASYNC = 0
            (method.invoke(mgr, ev, 0) as? Boolean) ?: true
        } catch (_: Throwable) {
            false
        } finally {
            ev.recycle()
        }
    }

    override fun isReady(): Boolean = inputManagerObj != null && injectMethod != null

    override fun touchDown(x: Float, y: Float): Boolean = synchronized(lock) {
        if (isDown) return true
        val now = SystemClock.uptimeMillis()
        downTime = now
        lastX = x
        lastY = y
        val ok = injectMotion(MotionEvent.ACTION_DOWN, x, y, now)
        if (ok) isDown = true
        ok
    }

    override fun touchUp(x: Float, y: Float): Boolean = synchronized(lock) {
        if (!isDown) return true
        val ok = injectMotion(MotionEvent.ACTION_UP, lastX, lastY, downTime)
        isDown = false
        ok
    }

    override fun tap(x: Float, y: Float, holdMs: Long): Boolean {
        if (!touchDown(x, y)) return false
        try {
            Thread.sleep(holdMs.coerceIn(25L, 250L))
        } catch (_: InterruptedException) {
        }
        return touchUp(x, y)
    }

    override fun forceRelease() = synchronized(lock) {
        if (isDown) {
            injectMotion(MotionEvent.ACTION_UP, lastX, lastY, downTime)
            isDown = false
        }
    }

    override fun destroy() {
        forceRelease()
        exitProcess(0)
    }
}
