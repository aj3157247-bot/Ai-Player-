package com.aiplayer.companion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.DisplayMetrics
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
    private var badgeView: LearningBadgeView? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        AdviceLog.info("سرویس لمس متصل است؛ نمایش نشانگر لمس فعال شد")
    }

    /** Match MediaProjection's full-display coordinate space, not app-window metrics. */
    @Suppress("DEPRECATION")
    private fun realDisplayMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager)
        wm.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    private fun showMarker(x: Float, y: Float, label: String) {
        val wm = windowManager ?: return
        val dm = realDisplayMetrics()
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
                }, 700L)
            } catch (e: Exception) {
                AdviceLog.error("نمایش نشانگر لمس ناموفق بود: ${e.message}")
            }
        }
    }

    /** Shows or hides the "learning" mark at the top of the screen (it never takes touches). */
    private fun badge(on: Boolean, text: String) {
        val wm = windowManager ?: return
        mainHandler.post {
            try {
                if (!on) {
                    badgeView?.let { if (it.parent != null) wm.removeView(it) }
                    badgeView = null
                    return@post
                }
                val view = badgeView ?: LearningBadgeView(this).also { badgeView = it }
                view.setText(text)
                if (view.parent == null) {
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = 24
                        y = 10
                    }
                    wm.addView(view, params)
                }
            } catch (e: Exception) {
                AdviceLog.error("نمایش نشانگر یادگیری ناموفق بود: ${e.message}")
            }
        }
    }

    private fun tap(xFraction: Float, yFraction: Float, label: String, cardSelection: Boolean = false): Boolean {
        val dm = realDisplayMetrics()
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0 || xFraction !in 0.02f..0.98f || yFraction !in 0.02f..0.98f) {
            AdviceLog.error("لمس لغو شد: مختصات خارج از محدودهٔ امن است")
            if (cardSelection) CrBot.onCardSelectionCompleted(false) else CrBot.onPlacementCompleted(false)
            return false
        }
        val x = xFraction * dm.widthPixels
        val y = yFraction * dm.heightPixels
        showMarker(xFraction, yFraction, label)
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 85))
            .build()
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                AdviceLog.info("لمس تأیید شد: $label | x=${x.toInt()} y=${y.toInt()}")
                if (cardSelection) {
                    val placement = CrBot.onCardSelectionCompleted(true)
                    if (placement is GameAction.Tap) {
                        // Wait for the first gesture's completion before dispatching the tile tap.
                        mainHandler.postDelayed({ tap(placement.x, placement.y, placement.label) }, 280L)
                    }
                } else {
                    CrBot.onPlacementCompleted(true)
                }
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                AdviceLog.error("لمس لغو شد: $label")
                if (cardSelection) CrBot.onCardSelectionCompleted(false) else CrBot.onPlacementCompleted(false)
            }
        }, mainHandler).also { accepted ->
            if (!accepted) {
                if (cardSelection) CrBot.onCardSelectionCompleted(false) else CrBot.onPlacementCompleted(false)
            }
        }
    }

    /**
     * Plays a card as ONE gesture: tap the card, then tap the tile a moment later. The old way sent two separate
     * gestures and waited for the first one to be confirmed (about 0.5 s); this one takes about 0.2 s.
     */
    private fun play(a: GameAction.Play): Boolean {
        val dm = realDisplayMetrics()
        val okRange = 0.02f..0.98f
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0 ||
            a.cardX !in okRange || a.cardY !in okRange || a.tileX !in okRange || a.tileY !in okRange) {
            AdviceLog.error("لمس لغو شد: مختصات خارج از محدودهٔ امن است")
            CrBot.onPlacementCompleted(false)
            return false
        }
        val cx = a.cardX * dm.widthPixels
        val cy = a.cardY * dm.heightPixels
        val tx = a.tileX * dm.widthPixels
        val ty = a.tileY * dm.heightPixels
        showMarker(a.tileX, a.tileY, a.label)
        val cardPath = Path().apply { moveTo(cx, cy) }
        val tilePath = Path().apply { moveTo(tx, ty) }
        val gesture = if (dragMode) {
            val drag = Path().apply {
                moveTo(cx, cy)
                lineTo(tx, ty)
            }
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(drag, 0, 300L)).build()
        } else {
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(cardPath, 0, TAP_MS))
                .addStroke(GestureDescription.StrokeDescription(tilePath, TAP_MS + CARD_TO_TILE_GAP_MS, TAP_MS))
                .build()
        }
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                AdviceLog.info("کارت گذاشته شد: ${a.label}")
                CrBot.onPlacementCompleted(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                AdviceLog.error("لمس لغو شد: ${a.label}")
                CrBot.onPlacementCompleted(false)
            }
        }, mainHandler)
        // Android may reject a gesture before callbacks are delivered. Release the bot's in-flight lock
        // immediately so one rejected dispatch cannot freeze all subsequent decisions.
        if (!accepted) {
            AdviceLog.error("سیستم اندروید لمس ترکیبی را نپذیرفت: ${a.label}")
            CrBot.onPlacementCompleted(false)
        }
        return accepted
    }

    /** A plain tap used only by the TV Royale navigator (never for playing cards). */
    private fun plainTap(xFraction: Float, yFraction: Float): Boolean {
        val dm = realDisplayMetrics()
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0 || xFraction !in 0.02f..0.98f || yFraction !in 0.02f..0.98f) return false
        val path = Path().apply { moveTo(xFraction * dm.widthPixels, yFraction * dm.heightPixels) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 70))
            .build()
        showMarker(xFraction, yFraction, "TV Royale")
        return dispatchGesture(gesture, null, null)
    }

    private fun plainSwipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val dm = realDisplayMetrics()
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) return false
        val path = Path().apply {
            moveTo(x1 * dm.widthPixels, y1 * dm.heightPixels)
            lineTo(x2 * dm.widthPixels, y2 * dm.heightPixels)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    override fun onDestroy() {
        try { badgeView?.let { if (it.parent != null) windowManager?.removeView(it) } } catch (_: Exception) { }
        badgeView = null
        try { markerView?.let { if (it.parent != null) windowManager?.removeView(it) } } catch (_: Exception) { }
        markerView = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: AutoTouchService? = null
            private set
        fun setLearningBadge(on: Boolean, text: String) {
            instance?.badge(on, text)
        }

        /** Pause between the card tap and the tile tap inside one play gesture. */
        private const val TAP_MS = 55L
        private const val CARD_TO_TILE_GAP_MS = 130L

        /** When card taps keep failing, the bot switches to dragging the card onto the tile (one gesture) and back. */
        @Volatile var dragMode: Boolean = false

        fun perform(action: GameAction): Boolean {
            if (CrMode.learning) return false   // learning never plays cards
            val service = instance ?: return false
            return when (action) {
                is GameAction.Tap -> service.tap(action.x, action.y, action.label, action.cardSelection)
                is GameAction.Play -> service.play(action)
                else -> true
            }
        }

        /** TV Royale navigation (press Watch, scroll, go back). Only allowed in the video-learning mode. */
        fun tvTap(x: Float, y: Float): Boolean {
            if (CrMode.current != CrRunMode.LEARN_VIDEO) return false
            return instance?.plainTap(x, y) ?: false
        }

        fun tvSwipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 380L): Boolean {
            if (CrMode.current != CrRunMode.LEARN_VIDEO) return false
            return instance?.plainSwipe(x1, y1, x2, y2, ms) ?: false
        }

        fun tvBack(): Boolean {
            if (CrMode.current != CrRunMode.LEARN_VIDEO) return false
            return instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
        }
    }
}

private class TouchMarkerView(context: android.content.Context) : View(context) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 5f }
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.YELLOW; strokeWidth = 4f }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 34f; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC202020.toInt() }
    private var px = 0f
    private var py = 0f
    private var label = "لمس"

    fun update(x: Float, y: Float, value: String) { px = x; py = y; label = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = 31f
        canvas.drawCircle(px, py, r, ring)
        canvas.drawLine(px - 45f, py, px + 45f, py, cross)
        canvas.drawLine(px, py - 45f, px, py + 45f, cross)
        val shown = label.take(34)
        val width = min(560f, text.measureText(shown) + 28f)
        val left = (px - width / 2f).coerceIn(8f, (this.width - width - 8f).coerceAtLeast(8f))
        val top = (py - 78f).coerceAtLeast(8f)
        canvas.drawRoundRect(left, top, left + width, top + 48f, 12f, 12f, bg)
        canvas.drawText(shown, left + 14f, top + 34f, text)
    }
}

/** A small red "recording" mark: a blinking dot and the number of plays learned. */
private class LearningBadgeView(context: android.content.Context) : View(context) {
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6B3261E.toInt() }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 30f; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private var label = "در حال یادگیری"
    private var on = true
    private val tick = object : Runnable {
        override fun run() {
            on = !on
            invalidate()
            postDelayed(this, 600L)
        }
    }

    fun setText(value: String) {
        label = value
        requestLayout()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        postDelayed(tick, 600L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((text.measureText(label) + 78f).toInt(), 56)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 28f, 28f, bg)
        if (on) canvas.drawCircle(30f, height / 2f, 10f, dot)
        canvas.drawText(label, 54f, height / 2f + 10f, text)
    }
}
