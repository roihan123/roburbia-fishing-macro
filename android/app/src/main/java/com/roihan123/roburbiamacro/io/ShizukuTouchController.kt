package com.roihan123.roburbiamacro.io

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.roihan123.roburbiamacro.BuildConfig
import com.roihan123.roburbiamacro.engine.MacroRepository
import com.roihan123.roburbiamacro.engine.TouchController
import com.roihan123.roburbiamacro.shizuku.IShizukuInputService
import rikka.shizuku.Shizuku

/**
 * Manages binding to the privileged ShizukuInputService for 60 Hz instant touch injection.
 * Gracefully degrades when Shizuku is not installed/running or permission is not yet granted.
 */
class ShizukuTouchController(private val context: Context) : TouchController {

    companion object {
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 12301
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

        fun isShizukuInstalled(context: Context): Boolean =
            runCatching {
                context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
                true
            }.getOrDefault(false)

        fun isShizukuBinderAlive(): Boolean =
            runCatching { Shizuku.pingBinder() }.getOrDefault(false)

        fun hasShizukuPermission(): Boolean =
            if (!isShizukuBinderAlive()) false
            else runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)

        fun statusSummary(context: Context): String = when {
            !isShizukuInstalled(context) -> "Shizuku not installed (optional)"
            !isShizukuBinderAlive() -> "Shizuku installed — start Shizuku service"
            !hasShizukuPermission() -> "Shizuku running — tap to grant permission"
            else -> "Shizuku Ready (60 Hz Pro)"
        }
    }

    @Volatile
    private var service: IShizukuInputService? = null
    @Volatile
    private var holding = false
    private var bound = false
    private var lastX = 0f
    private var lastY = 0f

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, ShizukuInputService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("shizuku_input")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                val svc = IShizukuInputService.Stub.asInterface(binder)
                service = svc
                MacroRepository.setShizukuReady(runCatching { svc.isReady() }.getOrDefault(false))
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            holding = false
            MacroRepository.setShizukuReady(false)
        }
    }

    fun bindIfPermitted() {
        if (!hasShizukuPermission()) {
            MacroRepository.setShizukuReady(false)
            return
        }
        if (bound && service != null) return
        runCatching {
            Shizuku.bindUserService(userServiceArgs, connection)
            bound = true
        }
    }

    fun unbind() {
        forceRelease()
        if (bound) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            bound = false
        }
        service = null
        MacroRepository.setShizukuReady(false)
    }

    override val modeName: String get() = "Shizuku 60Hz"

    override val isReady: Boolean
        get() = service != null && runCatching { service?.isReady() == true }.getOrDefault(false)

    override val isHolding: Boolean get() = holding

    override fun pressAt(x: Float, y: Float) {
        if (holding) return
        lastX = x
        lastY = y
        val ok = runCatching { service?.touchDown(x, y) == true }.getOrDefault(false)
        if (ok) holding = true
    }

    override fun release() {
        if (!holding) return
        runCatching { service?.touchUp(lastX, lastY) }
        holding = false
    }

    override fun tapAt(x: Float, y: Float, holdMs: Long) {
        holding = false
        runCatching { service?.tap(x, y, holdMs) }
    }

    override fun forceRelease() {
        runCatching { service?.forceRelease() }
        holding = false
    }
}
