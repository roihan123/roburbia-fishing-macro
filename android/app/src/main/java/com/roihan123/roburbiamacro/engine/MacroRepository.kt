package com.roihan123.roburbiamacro.engine

import android.content.Context
import com.roihan123.roburbiamacro.model.CalibrationTarget
import com.roihan123.roburbiamacro.model.IntRect
import com.roihan123.roburbiamacro.model.MacroConfig
import com.roihan123.roburbiamacro.model.MacroSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide reactive bridge between MainActivity (Compose UI),
 * MacroForegroundService, OverlayManager, and MacroAccessibilityService.
 */
object MacroRepository {
    private val _config = MutableStateFlow(MacroConfig())
    val config: StateFlow<MacroConfig> = _config.asStateFlow()

    private val _snapshot = MutableStateFlow(MacroSnapshot())
    val snapshot: StateFlow<MacroSnapshot> = _snapshot.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _accessibilityConnected = MutableStateFlow(false)
    val accessibilityConnected: StateFlow<Boolean> = _accessibilityConnected.asStateFlow()

    private val _shizukuReady = MutableStateFlow(false)
    val shizukuReady: StateFlow<Boolean> = _shizukuReady.asStateFlow()

    private val _dimmerActive = MutableStateFlow(false)
    val dimmerActive: StateFlow<Boolean> = _dimmerActive.asStateFlow()

    // Live service action hooks (bound while MacroForegroundService is alive)
    @Volatile var onToggleMacro: (() -> Pair<Boolean, String>)? = null
    @Volatile var onStopMacro: (() -> Unit)? = null
    @Volatile var onResetStats: (() -> Unit)? = null
    @Volatile var onTestDiscord: (() -> Pair<Boolean, String>)? = null
    @Volatile var onSendRecapNow: (() -> Unit)? = null
    @Volatile var onStartCalibration: ((CalibrationTarget) -> Unit)? = null
    @Volatile var onToggleDimmer: (() -> Unit)? = null
    @Volatile var onConfigApplied: ((MacroConfig) -> Unit)? = null

    fun init(context: Context) {
        _config.value = MacroConfig.load(context.applicationContext)
    }

    fun updateConfig(context: Context, transform: (MacroConfig) -> MacroConfig) {
        val next = transform(_config.value)
        _config.value = next
        MacroConfig.save(context.applicationContext, next)
        onConfigApplied?.invoke(next)
    }

    fun saveCalibration(context: Context, target: CalibrationTarget, rect: IntRect?) {
        updateConfig(context) { cfg ->
            when (target) {
                CalibrationTarget.BUTTON -> cfg.copy(buttonRect = rect)
                CalibrationTarget.BAR -> cfg.copy(barRect = rect)
                CalibrationTarget.CAST_BAR -> cfg.copy(castBarRect = rect)
                CalibrationTarget.CATCH_CARD -> cfg.copy(catchCardRect = rect)
            }
        }
    }

    fun publishSnapshot(snap: MacroSnapshot) {
        _snapshot.value = snap
    }

    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
        if (!running) {
            _dimmerActive.value = false
            _snapshot.value = _snapshot.value.copy(running = false, state = "PAUSED")
        }
    }

    fun setAccessibilityConnected(connected: Boolean) {
        _accessibilityConnected.value = connected
    }

    fun setShizukuReady(ready: Boolean) {
        _shizukuReady.value = ready
    }

    fun setDimmerActive(active: Boolean) {
        _dimmerActive.value = active
    }
}
