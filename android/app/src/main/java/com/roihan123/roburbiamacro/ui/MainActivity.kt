package com.roihan123.roburbiamacro.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import com.roihan123.roburbiamacro.engine.MacroRepository
import com.roihan123.roburbiamacro.io.MacroAccessibilityService
import com.roihan123.roburbiamacro.io.ShizukuTouchController
import com.roihan123.roburbiamacro.service.MacroForegroundService
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {

    private val overlayGrantedState = mutableStateOf(false)
    private val batteryExemptState = mutableStateOf(false)
    private val shizukuStatusState = mutableStateOf("")

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            MacroForegroundService.startWithProjection(this, result.resultCode, data)
            Toast.makeText(
                this,
                "Floating pill active! Open Roblox & calibrate with BOX.",
                Toast.LENGTH_LONG,
            ).show()
        } else {
            Toast.makeText(this, "Screen capture permission is required.", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestScreenCapture()
    }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { reqCode, grantResult ->
        if (reqCode == ShizukuTouchController.SHIZUKU_PERMISSION_REQUEST_CODE) {
            refreshSystemStatuses()
            val ok = grantResult == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                if (ok) "Shizuku 60 Hz permission granted!" else "Shizuku permission denied.",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private val shizukuBinderListener = Shizuku.OnBinderReceivedListener {
        refreshSystemStatuses()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MacroRepository.init(this)

        runCatching {
            Shizuku.addRequestPermissionResultListener(shizukuPermListener)
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener)
        }
        refreshSystemStatuses()

        setContent {
            MacroAppScreen(
                overlayGranted = overlayGrantedState.value,
                batteryExempt = batteryExemptState.value,
                shizukuStatus = shizukuStatusState.value,
                onRequestOverlay = { openOverlayPermission() },
                onOpenAccessibility = { openAccessibilitySettings() },
                onRequestBatteryExempt = { openBatteryOptimization() },
                onRequestShizuku = { requestShizukuPermission() },
                onLaunchFloatingMacro = { launchFloatingMacroFlow() },
                onStopFloatingMacro = { MacroForegroundService.stopService(this) },
                onOpenRoblox = { launchRobloxApp() },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemStatuses()
    }

    override fun onDestroy() {
        runCatching {
            Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderListener)
        }
        super.onDestroy()
    }

    private fun refreshSystemStatuses() {
        overlayGrantedState.value = Settings.canDrawOverlays(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        batteryExemptState.value = pm.isIgnoringBatteryOptimizations(packageName)
        MacroRepository.setAccessibilityConnected(MacroAccessibilityService.instance != null)
        shizukuStatusState.value = ShizukuTouchController.statusSummary(this)
    }

    private fun openOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(intent) }
    }

    private fun openAccessibilitySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimization() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun requestShizukuPermission() {
        if (!ShizukuTouchController.isShizukuInstalled(this)) {
            Toast.makeText(
                this,
                "Install Shizuku from Play Store / GitHub to enable 60 Hz Pro mode.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        if (!ShizukuTouchController.isShizukuBinderAlive()) {
            Toast.makeText(
                this,
                "Open the Shizuku app and start it via Wireless Debugging first.",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        if (ShizukuTouchController.hasShizukuPermission()) {
            Toast.makeText(this, "Shizuku 60 Hz permission is already granted!", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            Shizuku.requestPermission(ShizukuTouchController.SHIZUKU_PERMISSION_REQUEST_CODE)
        }
    }

    private fun launchFloatingMacroFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant 'Display over other apps' first.", Toast.LENGTH_SHORT).show()
            openOverlayPermission()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        requestScreenCapture()
    }

    private fun requestScreenCapture() {
        val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpMgr.createScreenCaptureIntent())
    }

    private fun launchRobloxApp() {
        val intent = packageManager.getLaunchIntentForPackage("com.roblox.client")
        if (intent != null) {
            startActivity(intent)
        } else {
            Toast.makeText(this, "Roblox app is not installed on this device.", Toast.LENGTH_SHORT).show()
        }
    }
}
