package com.aiplayer.companion

import android.content.Context

object AiSettings {
    @Volatile var appContext: Context? = null
}

object AdviceLog {
    @Volatile var lastText: String = "آماده"
        private set
    fun info(message: String) { lastText = message }
    fun error(message: String) { lastText = message }
}

sealed class GameAction {
    object Wait : GameAction()
    data class Tap(val x: Float, val y: Float, val label: String = "لمس", val cardSelection: Boolean = false) : GameAction()
}
