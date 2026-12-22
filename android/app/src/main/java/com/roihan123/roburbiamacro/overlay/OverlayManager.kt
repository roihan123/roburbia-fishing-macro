package com.roihan123.roburbiamacro.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.roihan123.roburbiamacro.R
import com.roihan123.roburbiamacro.engine.MacroRepository
import com.roihan123.roburbiamacro.io.ScreenCapturer
import com.roihan123.roburbiamacro.model.CalibrationTarget
import com.roihan123.roburbiamacro.model.MacroConfig
import com.roihan123.roburbiamacro.model.MacroSnapshot
import kotlin.math.abs

/**
 * Manages the minimalist floating control pill, expandable in-game calibration drawer,
 * freeze-frame drag-to-box calibrator, and hardware AFK Ultra-Dim brightness saver.
 *
 * NOTE on AFK Ultra-Dim:
 *  Uses WindowManager.LayoutParams.screenBrightness = 0.01f + FLAG_KEEP_SCREEN_ON
 *  instead of drawing a black veil over Roblox — so the OLED panel drops to 1% power
 *  while MediaProjection STILL captures 100% full-brightness crisp game pixels!
 */
class OverlayManager(
    private val context: Context,
    private val capturer: ScreenCapturer,
    private val onTogglePlay: () -> Unit,
    private val onCloseService: () -> Unit,
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dp = context.resources.displayMetrics.density

    private var pillRoot: LinearLayout? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var pillBar: LinearLayout? = null
    private var calDrawer: LinearLayout? = null
    private var statusDot: View? = null
    private var statusText: TextView? = null
    private var playBtn: TextView? = null
    private var dimBtn: TextView? = null
    private var collapsedIcon: ImageView? = null
    private var expandedContent: LinearLayout? = null

    private var calibrationView: View? = null

    private var isCollapsed = false
    private var isDrawerOpen = false
    private var isDimmed = MacroRepository.config.value.oledDimmer
    private var accentColor = parseAccent(MacroRepository.config.value.accentHex)
    private var darkTheme = MacroRepository.config.value.darkTheme

    fun showFloatingPill() {
        mainHandler.post {
            if (pillRoot != null) return@post
            buildPillView()
            applyTheme(MacroRepository.config.value)
            applyBrightnessFlag()
            MacroRepository.setDimmerActive(isDimmed)
        }
    }

    private fun buildPillView() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Main compact horizontal pill bar
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        // 123 logo button (tap to collapse/expand, drag to move pill)
        val logo = ImageView(context).apply {
            setImageResource(R.drawable.logo_123)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
        }
        collapsedIcon = logo
        bar.addView(logo)

        // Expanded content container
        val expanded = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginStart = dp(8)
                marginEnd = dp(6)
            }
        }
        statusDot = dot
        expanded.addView(dot)

        val status = TextView(context).apply {
            text = "PAUSED • 0"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        statusText = status
        expanded.addView(status)

        val play = makePillBtn("▶") { onTogglePlay() }
        playBtn = play
        expanded.addView(play, btnLp(marginStartDp = 10))

        val cal = makePillBtn("BOX") { toggleCalibrationDrawer() }
        expanded.addView(cal, btnLp(marginStartDp = 6))

        val dim = makePillBtn("DIM") { toggleDimmer() }
        dimBtn = dim
        expanded.addView(dim, btnLp(marginStartDp = 6))

        val close = makePillBtn("✕") { onCloseService() }
        expanded.addView(close, btnLp(marginStartDp = 6))

        expandedContent = expanded
        bar.addView(expanded)
        pillBar = bar
        root.addView(bar)

        // Expandable in-game Calibration Drawer (4 ROI buttons)
        val drawer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            visibility = View.GONE
        }
        calDrawer = drawer
        rebuildDrawerButtons()
        root.addView(
            drawer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(18)
            y = dp(90)
        }

        // Smooth drag-to-move on the 123 logo & status area; tap logo toggles collapse
        var downRawX = 0f
        var downRawY = 0f
        var startWinX = 0
        var startWinY = 0
        var moved = false

        val dragListener = View.OnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startWinX = params.x
                    startWinY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).toInt()
                    val dy = (ev.rawY - downRawY).toInt()
                    if (abs(dx) > dp(4) || abs(dy) > dp(4)) moved = true
                    if (moved) {
                        params.x = startWinX + dx
                        params.y = startWinY + dy
                        runCatching { wm.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleCollapsed()
                    true
                }
                else -> false
            }
        }
        logo.setOnTouchListener(dragListener)
        status.setOnTouchListener(dragListener)

        pillRoot = root
        pillParams = params
        runCatching { wm.addView(root, params) }
    }

    private fun rebuildDrawerButtons() {
        val drawer = calDrawer ?: return
        drawer.removeAllViews()
        val cfg = MacroRepository.config.value

        fun addTargetBtn(label: String, calibrated: Boolean, target: CalibrationTarget) {
            val mark = if (calibrated) "✓ " else ""
            val btn = makePillBtn("$mark$label") {
                isDrawerOpen = false
                drawer.visibility = View.GONE
                openCalibration(target)
            }
            drawer.addView(btn, btnLp(marginStartDp = if (drawer.childCount == 0) 0 else 5))
        }

        addTargetBtn("Button", cfg.buttonRect != null, CalibrationTarget.BUTTON)
        addTargetBtn("FishBar", cfg.barRect != null, CalibrationTarget.BAR)
        addTargetBtn("CastBar", cfg.castBarRect != null, CalibrationTarget.CAST_BAR)
        addTargetBtn("Card", cfg.catchCardRect != null, CalibrationTarget.CATCH_CARD)
    }

    private fun toggleCollapsed() {
        isCollapsed = !isCollapsed
        expandedContent?.visibility = if (isCollapsed) View.GONE else View.VISIBLE
        if (isCollapsed) {
            isDrawerOpen = false
            calDrawer?.visibility = View.GONE
        }
    }

    private fun toggleCalibrationDrawer() {
        isDrawerOpen = !isDrawerOpen
        if (isDrawerOpen) rebuildDrawerButtons()
        calDrawer?.visibility = if (isDrawerOpen) View.VISIBLE else View.GONE
    }

    fun toggleDimmer() {
        mainHandler.post {
            isDimmed = !isDimmed
            applyBrightnessFlag()
            MacroRepository.setDimmerActive(isDimmed)
            updateDimButtonStyle()
            Toast.makeText(
                context,
                if (isDimmed) "AFK Ultra-Dim ON (1% brightness, vision stays full bright)"
                else "Normal brightness restored",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun applyBrightnessFlag() {
        val root = pillRoot ?: return
        val params = pillParams ?: return
        params.screenBrightness = if (isDimmed) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        runCatching { wm.updateViewLayout(root, params) }
    }

    fun applyTheme(cfg: MacroConfig) {
        mainHandler.post {
            accentColor = parseAccent(cfg.accentHex)
            darkTheme = cfg.darkTheme
            val bg = if (darkTheme) 0xEB121216.toInt() else 0xF2FFFFFF.toInt()
            val textCol = if (darkTheme) 0xFFF8F8FA.toInt() else 0xFF09090B.toInt()

            pillBar?.background = roundedBg(bg, dp(22).toFloat())
            calDrawer?.background = roundedBg(bg, dp(14).toFloat())
            statusText?.setTextColor(textCol)
            collapsedIcon?.setColorFilter(textCol)
            updateDimButtonStyle()
            rebuildDrawerButtons()
        }
    }

    private fun updateDimButtonStyle() {
        val btn = dimBtn ?: return
        if (isDimmed) {
            btn.background = roundedBg(accentColor, dp(10).toFloat())
            btn.setTextColor(Color.WHITE)
        } else {
            val alt = if (darkTheme) 0xFF23232B.toInt() else 0xFFE4E4EC.toInt()
            val fg = if (darkTheme) 0xFFF2F2F7.toInt() else 0xFF141418.toInt()
            btn.background = roundedBg(alt, dp(10).toFloat())
            btn.setTextColor(fg)
        }
    }

    fun updateSnapshot(snap: MacroSnapshot) {
        mainHandler.post {
            val pillLabel = when (snap.state) {
                "REELING" -> "REEL ${snap.detail}"
                "CASTING" -> if (snap.detail.contains("%")) {
                    "CAST ${snap.detail.substringAfter("Power ").substringBefore(" /")}"
                } else "CAST • ${snap.catches}"
                "WAITING_BITE" -> "WAIT • ${snap.catches}"
                "WAIT_MINIGAME" -> "HOOKED • ${snap.catches}"
                "POST_CATCH" -> "CAUGHT • ${snap.catches}"
                "WAIT_FOCUS" -> "ROBLOX?"
                else -> "${snap.state} • ${snap.catches}"
            }
            statusText?.text = pillLabel
            playBtn?.text = if (snap.running) "⏸" else "▶"
            playBtn?.background = roundedBg(
                if (snap.running) accentColor else (if (darkTheme) 0xFF23232B.toInt() else 0xFFE4E4EC.toInt()),
                dp(10).toFloat(),
            )
            playBtn?.setTextColor(
                if (snap.running) Color.WHITE else (if (darkTheme) Color.WHITE else Color.BLACK)
            )
            val dotCol = when {
                !snap.running -> 0xFF6B7280.toInt()
                snap.state == "REELING" || snap.state == "HOOKING" -> 0xFF22C55E.toInt()
                snap.state == "WAIT_FOCUS" -> 0xFFF59E0B.toInt()
                else -> accentColor
            }
            statusDot?.background = roundedBg(dotCol, dp(4).toFloat())
        }
    }

    fun openCalibration(target: CalibrationTarget) {
        mainHandler.post {
            if (calibrationView != null) return@post
            // Briefly hide floating pill so the frozen Roblox screenshot is completely unobstructed
            pillRoot?.visibility = View.INVISIBLE
            mainHandler.postDelayed({
                val bmp = capturer.grabFullBitmap()
                val cfg = MacroRepository.config.value
                val calView = CalibrationOverlayView(
                    context = context,
                    frozenBitmap = bmp,
                    target = target,
                    existingConfig = cfg,
                    accentHex = cfg.accentHex,
                ) { rect ->
                    closeCalibration(bmp)
                    if (rect != null) {
                        MacroRepository.saveCalibration(context, target, rect)
                        rebuildDrawerButtons()
                        Toast.makeText(
                            context,
                            "Saved ${target.title} (${rect.w}×${rect.h})",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
                calibrationView = calView
                runCatching { wm.addView(calView, lp) }.onFailure {
                    closeCalibration(bmp)
                }
            }, 90L)
        }
    }

    private fun closeCalibration(bmp: android.graphics.Bitmap?) {
        calibrationView?.let { v -> runCatching { wm.removeView(v) } }
        calibrationView = null
        runCatching { bmp?.recycle() }
        pillRoot?.visibility = View.VISIBLE
    }

    fun destroy() {
        mainHandler.post {
            calibrationView?.let { v -> runCatching { wm.removeView(v) } }
            calibrationView = null
            pillRoot?.let { v -> runCatching { wm.removeView(v) } }
            pillRoot = null
            pillParams = null
        }
    }

    private fun makePillBtn(label: String, onClick: () -> Unit): TextView {
        val alt = if (darkTheme) 0xFF23232B.toInt() else 0xFFE4E4EC.toInt()
        val fg = if (darkTheme) 0xFFF2F2F7.toInt() else 0xFF141418.toInt()
        return TextView(context).apply {
            text = label
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            background = roundedBg(alt, dp(10).toFloat())
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setOnClickListener { onClick() }
        }
    }

    private fun btnLp(marginStartDp: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { marginStart = dp(marginStartDp) }

    private fun roundedBg(color: Int, radiusPx: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(color)
    }

    private fun dp(v: Int): Int = (v * dp).toInt()

    private fun parseAccent(hex: String): Int =
        runCatching { Color.parseColor(hex) }.getOrDefault(0xFF3B82F6.toInt())
}
