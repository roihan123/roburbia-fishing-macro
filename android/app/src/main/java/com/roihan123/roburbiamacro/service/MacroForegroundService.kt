package com.roihan123.roburbiamacro.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.roihan123.roburbiamacro.R
import com.roihan123.roburbiamacro.engine.FishingMacroEngine
import com.roihan123.roburbiamacro.engine.MacroRepository
import com.roihan123.roburbiamacro.io.MacroAccessibilityService
import com.roihan123.roburbiamacro.io.ScreenCapturer
import com.roihan123.roburbiamacro.io.ShizukuTouchController
import com.roihan123.roburbiamacro.model.InputBackend
import com.roihan123.roburbiamacro.overlay.OverlayManager
import com.roihan123.roburbiamacro.telemetry.TelemetryManager
import com.roihan123.roburbiamacro.ui.MainActivity
import java.io.File

/**
 * Android 14/15/16 compliant MediaProjection Foreground Service hosting:
 *  - ScreenCapturer (MediaProjection + auto-rotating ImageReader)
 *  - FishingMacroEngine (6-state loop + Discord TelemetryManager)
 *  - OverlayManager (floating control pill, freeze-frame calibrator, OLED dimmer)
 *  - ShizukuTouchController (optional 60 Hz pro touch backend)
 */
class MacroForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "roburbia_macro_channel"
        private const val NOTIF_ID = 12345

        const val ACTION_START = "com.roihan123.roburbiamacro.ACTION_START"
        const val ACTION_TOGGLE = "com.roihan123.roburbiamacro.ACTION_TOGGLE"
        const val ACTION_STOP = "com.roihan123.roburbiamacro.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        fun startWithProjection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, MacroForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, MacroForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var capturer: ScreenCapturer? = null
    private var shizukuController: ShizukuTouchController? = null
    private var engine: FishingMacroEngine? = null
    private var overlayManager: OverlayManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        MacroRepository.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                teardown()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                engine?.toggleMacro()
                return START_STICKY
            }
            ACTION_START -> {
                // CRITICAL Android 14/15/16 order: call startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection()!
                startAsMediaProjectionForeground("Floating macro ready")

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || data == null) {
                    Toast.makeText(this, "Screen capture permission cancelled", Toast.LENGTH_SHORT).show()
                    stopSelf()
                    return START_NOT_STICKY
                }

                setupSession(resultCode, data)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsMediaProjectionForeground(statusText: String) {
        val notif = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun setupSession(resultCode: Int, data: Intent) {
        teardown()

        val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mpMgr.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Toast.makeText(this, "MediaProjection error: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        if (projection == null) {
            stopSelf()
            return
        }

        // Acquire partial wakelock so CPU stays responsive for AFK fishing
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RoburbiaMacro::AfkEngine").apply {
            setReferenceCounted(false)
            acquire()
        }

        val cap = ScreenCapturer(this, projection) {
            // System revoked MediaProjection (e.g. user clicked stop casting in status bar)
            teardown()
            stopSelf()
        }
        cap.start()
        capturer = cap

        val shizuku = ShizukuTouchController(this).apply { bindIfPermitted() }
        shizukuController = shizuku

        val logsDir = File(getExternalFilesDir(null) ?: filesDir, "logs")
        val telemetry = TelemetryManager(logsDir = logsDir)

        val eng = FishingMacroEngine(
            grabber = cap,
            touchProvider = { backend ->
                if (backend == InputBackend.SHIZUKU) shizuku else MacroAccessibilityService.touchController
            },
            isRobloxFocused = { MacroAccessibilityService.isRobloxForeground() },
            telemetry = telemetry,
            onSnapshot = { snap ->
                MacroRepository.publishSnapshot(snap)
                overlayManager?.updateSnapshot(snap)
            },
        )
        eng.updateConfig(MacroRepository.config.value)
        eng.startWorker()
        engine = eng

        val overlay = OverlayManager(
            context = this,
            capturer = cap,
            onTogglePlay = {
                val (started, msg) = eng.toggleMacro()
                if (!started && !msg.contains("paused", ignoreCase = true)) {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                updateNotification(if (started) "AFK Fishing Running" else "Macro Paused")
            },
            onCloseService = {
                teardown()
                stopSelf()
            },
        )
        overlay.showFloatingPill()
        overlayManager = overlay

        // Bind live hooks for MainActivity
        MacroRepository.onToggleMacro = {
            val res = eng.toggleMacro()
            updateNotification(if (res.first) "AFK Fishing Running" else "Macro Paused")
            res
        }
        MacroRepository.onStopMacro = { eng.stopMacro() }
        MacroRepository.onResetStats = { eng.resetStats() }
        MacroRepository.onTestDiscord = { telemetry.sendTestMessageBlocking() }
        MacroRepository.onSendRecapNow = { telemetry.sendSummaryNow(rotateBucket = false) }
        MacroRepository.onStartCalibration = { target ->
            eng.stopMacro()
            overlay.openCalibration(target)
        }
        MacroRepository.onToggleDimmer = { overlay.toggleDimmer() }
        MacroRepository.onConfigApplied = { cfg ->
            eng.updateConfig(cfg)
            if (cfg.inputBackend == InputBackend.SHIZUKU) {
                shizuku.bindIfPermitted()
            }
            overlay.applyTheme(cfg)
        }

        MacroRepository.setServiceRunning(true)
    }

    private fun teardown() {
        MacroRepository.onToggleMacro = null
        MacroRepository.onStopMacro = null
        MacroRepository.onResetStats = null
        MacroRepository.onTestDiscord = null
        MacroRepository.onSendRecapNow = null
        MacroRepository.onStartCalibration = null
        MacroRepository.onToggleDimmer = null
        MacroRepository.onConfigApplied = null

        runCatching { overlayManager?.destroy() }
        overlayManager = null
        runCatching { engine?.shutdown() }
        engine = null
        runCatching { shizukuController?.unbind() }
        shizukuController = null
        runCatching { capturer?.close() }
        capturer = null
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null

        MacroRepository.setServiceRunning(false)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Roburbia Fishing Macro",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active while the floating AFK fishing macro is running"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MacroForegroundService::class.java).setAction(ACTION_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, MacroForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.logo_123)
            .setContentTitle("Roburbia Fishing Macro • by roihan123")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "Play / Pause", toggleIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }
}
