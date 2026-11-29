package com.aiplayer.companion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.min

/** Executes bot gestures and draws a temporary, non-touchable marker at every requested touch. */
class AutoTouchService : AccessibilityService() {
    private var windowManager: WindowManager? = null
    private var markerView: TouchMarkerView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var markerToken = 0

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        AdviceLog.info("سرویس لمس متصل است؛ نمایش نشانگر لمس فعال شد")
    }

    private fun showMarker(x: Float, y: Float, label: String) {
        val wm = windowManager ?: return
        val dm = resources.displayMetrics
        val px = x.coerceIn(0.01f, 0.99f) * dm.widthPixels
        val py = y.coerceIn(0.01f, 0.99f) * dm.heightPixels
        mainHandler.post {
            try {
                val view = markerView ?: TouchMarkerView(this).also { markerView = it }
                view.update(px, py, label)
                if (view.parent == null) {
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT
                    ).apply { gravity = Gravity.TOP or Gravity.START }
                    wm.addView(view, params)
                }
                val token = ++markerToken
                mainHandler.postDelayed({
                    if (token == markerToken) {
                        try { if (view.parent != null) wm.removeView(view) } catch (_: Exception) { }
                    }
                }, 1800L)
            } catch (e: Exception) {
                AdviceLog.error("نمایش نشانگر لمس ناموفق بود: ${e.message}")
            }
        }
    }

    private fun tap(xFraction: Float, yFraction: Float, label: String): Boolean {
        val dm = resources.displayMetrics
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0 || xFraction !in 0.02f..0.98f || yFraction !in 0.02f..0.98f) {
            AdviceLog.error("لمس لغو شد: مختصات خارج از محدودهٔ امن است")
            CrBot.onTouchResult(label, false)
            return false
        }
        val x = xFraction * dm.widthPixels
        val y = yFraction * dm.heightPixels
        showMarker(xFraction, yFraction, label)
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 85))
            .build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                AdviceLog.info("لمس اجرا شد: $label | x=${x.toInt()} y=${y.toInt()}")
                CrBot.onTouchResult(label, true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                AdviceLog.error("لمس لغو شد: $label")
                CrBot.onTouchResult(label, false)
            }
        }, mainHandler)
        if (!accepted) CrBot.onTouchResult(label, false)
        return accepted
    }

    override fun onDestroy() {
        try { markerView?.let { if (it.parent != null) windowManager?.removeView(it) } } catch (_: Exception) { }
        markerView = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: AutoTouchService? = null
            private set
        fun perform(action: GameAction): Boolean {
            val service = instance
            if (service == null) {
                if (action is GameAction.Tap) CrBot.onTouchResult(action.label, false)
                return false
            }
            return if (action is GameAction.Tap) service.tap(action.x, action.y, action.label) else true
        }
    }
}

private class TouchMarkerView(context: android.content.Context) : View(context) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 5f }
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.YELLOW; strokeWidth = 4f }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 34f; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC202020.toInt() }
    private data class Mark(val x: Float, val y: Float, val label: String)
    private val marks = ArrayList<Mark>()

    fun update(x: Float, y: Float, value: String) {
        marks.add(Mark(x, y, value))
        while (marks.size > 4) marks.removeAt(0)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for ((index, mark) in marks.withIndex()) {
            val r = if (index == marks.lastIndex) 31f else 23f
            canvas.drawCircle(mark.x, mark.y, r, ring)
            canvas.drawLine(mark.x - 45f, mark.y, mark.x + 45f, mark.y, cross)
            canvas.drawLine(mark.x, mark.y - 45f, mark.x, mark.y + 45f, cross)
            val shown = mark.label.take(34)
            val width = min(560f, text.measureText(shown) + 28f)
            val left = (mark.x - width / 2f).coerceIn(8f, (this.width - width - 8f).coerceAtLeast(8f))
            val top = (mark.y - 78f - index * 52f).coerceAtLeast(8f)
            canvas.drawRoundRect(left, top, left + width, top + 48f, 12f, 12f, bg)
            canvas.drawText(shown, left + 14f, top + 34f, text)
        }
    }
}
