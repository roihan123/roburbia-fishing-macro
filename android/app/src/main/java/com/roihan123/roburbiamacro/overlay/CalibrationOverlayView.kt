package com.roihan123.roburbiamacro.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.roihan123.roburbiamacro.model.CalibrationTarget
import com.roihan123.roburbiamacro.model.IntRect
import com.roihan123.roburbiamacro.model.MacroConfig
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Fullscreen freeze-frame drag-to-box calibration overlay.
 *
 * Displays the frozen Roblox screenshot edge-to-edge so even fast-disappearing
 * UI elements (Cast Power Bar, FISH ON! Water Bar, Catch Card) stay frozen
 * while the user drags a box with their finger, then confirms with Save.
 */
class CalibrationOverlayView(
    context: Context,
    private val frozenBitmap: Bitmap?,
    private val target: CalibrationTarget,
    private val existingConfig: MacroConfig,
    accentHex: String,
    private val onResult: (IntRect?) -> Unit,
) : FrameLayout(context) {

    private val accentColor: Int = runCatching { Color.parseColor(accentHex) }.getOrDefault(0xFF3B82F6.toInt())
    private var selectedRect: IntRect? = null
    private val saveButton: TextView

    private val drawCanvasView: DragBoxCanvas

    init {
        setBackgroundColor(Color.BLACK)

        drawCanvasView = DragBoxCanvas(context).also {
            addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        val dp = resources.displayMetrics.density
        val padH = (14 * dp).toInt()
        val padV = (10 * dp).toInt()

        // Top compact instruction + Cancel / Save bar
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xE6121216.toInt())
            setPadding(padH, padV, padH, padV)
        }

        val titleBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleText = TextView(context).apply {
            text = "Calibrate: ${target.title}"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        val hintText = TextView(context).apply {
            text = "${target.hint} • Drag to draw, then tap Save"
            setTextColor(0xFFB4B4C2.toInt())
            textSize = 11.5f
        }
        titleBlock.addView(titleText)
        titleBlock.addView(hintText)
        topBar.addView(titleBlock)

        val cancelBtn = TextView(context).apply {
            text = "Cancel"
            setTextColor(0xFFE2E2EA.toInt())
            setBackgroundColor(0xFF25252D.toInt())
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener { onResult(null) }
        }
        topBar.addView(
            cancelBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = (10 * dp).toInt()
            }
        )

        saveButton = TextView(context).apply {
            text = "Save Box"
            setTextColor(Color.WHITE)
            setBackgroundColor(accentColor)
            alpha = 0.45f
            isEnabled = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener {
                val rect = selectedRect
                if (rect != null && rect.isValid) onResult(rect)
            }
        }
        topBar.addView(
            saveButton,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = (8 * dp).toInt()
            }
        )

        addView(
            topBar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )
    }

    private inner class DragBoxCanvas(context: Context) : View(context) {
        private var startX = 0f
        private var startY = 0f
        private var curX = 0f
        private var curY = 0f
        private var hasSelection = false

        private val dimPaint = Paint().apply { color = 0x66000000 }
        private val clearFillPaint = Paint().apply {
            color = (accentColor and 0x00FFFFFF) or 0x26000000
            style = Paint.Style.FILL
        }
        private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 3f * resources.displayMetrics.density
        }
        private val existingStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x88FFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * resources.displayMetrics.density
            pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
        }
        private val labelBgPaint = Paint().apply { color = 0xCC0D0D12.toInt() }
        private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12f * resources.displayMetrics.density
            typeface = Typeface.MONOSPACE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = frozenBitmap
            if (bmp != null && !bmp.isRecycled) {
                canvas.drawBitmap(bmp, null, Rect(0, 0, width, height), null)
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)

            // Draw faint reference outlines for already-calibrated regions
            drawRef(canvas, existingConfig.buttonRect, "BTN")
            drawRef(canvas, existingConfig.barRect, "BAR")
            drawRef(canvas, existingConfig.castBarRect, "CAST")
            drawRef(canvas, existingConfig.catchCardRect, "CARD")

            if (hasSelection) {
                val left = min(startX, curX)
                val top = min(startY, curY)
                val right = max(startX, curX)
                val bottom = max(startY, curY)
                val rf = RectF(left, top, right, bottom)
                canvas.drawRect(rf, clearFillPaint)
                canvas.drawRect(rf, boxStrokePaint)

                val wPx = abs(right - left).toInt()
                val hPx = abs(bottom - top).toInt()
                val dimLabel = "${wPx} × ${hPx} px"
                val tw = labelTextPaint.measureText(dimLabel)
                val ly = max(120f, top - 10f)
                canvas.drawRect(left, ly - 30f, left + tw + 16f, ly + 6f, labelBgPaint)
                canvas.drawText(dimLabel, left + 8f, ly - 6f, labelTextPaint)
            }
        }

        private fun drawRef(canvas: Canvas, rect: IntRect?, tag: String) {
            if (rect == null || !rect.isValid) return
            val rf = RectF(rect.x.toFloat(), rect.y.toFloat(), rect.right.toFloat(), rect.bottom.toFloat())
            canvas.drawRect(rf, existingStrokePaint)
            canvas.drawText(tag, rf.left + 6f, rf.top + 26f, labelTextPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    curX = event.x
                    curY = event.y
                    hasSelection = true
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    curX = event.x
                    curY = event.y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    curX = event.x
                    curY = event.y
                    val bmp = frozenBitmap
                    val scaleX = if (bmp != null && width > 0) bmp.width.toFloat() / width else 1f
                    val scaleY = if (bmp != null && height > 0) bmp.height.toFloat() / height else 1f

                    val left = (min(startX, curX) * scaleX).toInt().coerceAtLeast(0)
                    val top = (min(startY, curY) * scaleY).toInt().coerceAtLeast(0)
                    val w = (abs(curX - startX) * scaleX).toInt()
                    val h = (abs(curY - startY) * scaleY).toInt()

                    val rect = IntRect(left, top, w, h)
                    if (rect.isValid) {
                        selectedRect = rect
                        saveButton.isEnabled = true
                        saveButton.alpha = 1f
                    } else {
                        selectedRect = null
                        saveButton.isEnabled = false
                        saveButton.alpha = 0.45f
                    }
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
