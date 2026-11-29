package com.aiplayer.companion

import android.content.Context

/** Android context bridge used by the existing on-device ONNX inference engine. */
object AiSettings {
    @Volatile var appContext: Context? = null
}

/** Minimal local status log; cloud AI framework is not wired into this Android target yet. */
object AdviceLog {
    @Volatile var lastText: String = "آماده"
        private set

    fun info(message: String) { lastText = message }
    fun error(message: String) { lastText = message }
}

/** Touch decisions produced by the local Clash Royale policy. */
sealed class GameAction {
    object Wait : GameAction()
    data class Tap(val x: Float, val y: Float) : GameAction()
}
