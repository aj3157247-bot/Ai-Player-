package com.aiplayer.companion

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicBoolean

/** Executes only the local bot's requested gestures. The user can stop capture from Ai-Player at any time. */
class AutoTouchService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onServiceConnected() {
        instance = this
        AdviceLog.info("سرویس لمس خودکار متصل شد")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun tap(xFraction: Float, yFraction: Float) {
        val dm = resources.displayMetrics
        val x = (xFraction.coerceIn(0f, 1f) * dm.widthPixels).coerceIn(1f, (dm.widthPixels - 1).toFloat())
        val y = (yFraction.coerceIn(0f, 1f) * dm.heightPixels).coerceIn(1f, (dm.heightPixels - 1).toFloat())
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 70))
            .build()
        dispatchGesture(gesture, null, null)
    }

    companion object {
        @Volatile var instance: AutoTouchService? = null
            private set
        fun perform(action: GameAction) {
            val service = instance ?: return
            if (action is GameAction.Tap) service.tap(action.x, action.y)
        }
    }
}
