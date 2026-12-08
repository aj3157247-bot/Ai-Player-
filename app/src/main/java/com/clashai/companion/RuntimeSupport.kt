package com.aiplayer.companion

import android.content.Context

object AiSettings {
    @Volatile var appContext: Context? = null
}

object AdviceLog {
    @Volatile var lastText: String = "آماده"
        private set
    fun info(message: String) { lastText = message; CrRecorder.note(message) }
    fun error(message: String) { lastText = message; CrRecorder.note(message) }
}

sealed class GameAction {
    object Wait : GameAction()
    data class Tap(val x: Float, val y: Float, val label: String = "لمس", val cardSelection: Boolean = false) : GameAction()
    /** Card tap and tile tap sent together as ONE gesture (much faster than two separate gestures). */
    data class Play(val cardX: Float, val cardY: Float, val tileX: Float, val tileY: Float, val label: String = "بازی کارت") : GameAction()
}
