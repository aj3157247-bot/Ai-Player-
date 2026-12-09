package com.aiplayer.companion

/**
 * Constant-velocity 2D Kalman filter in arena-tile coordinates.
 * State = [x, y, vx, vy].  The small fixed-size matrices keep this cheap on Android.
 */
class CrKalman2D(x0: Double, y0: Double) {
    var x: Double = x0
        private set
    var y: Double = y0
        private set
    var vx: Double = 0.0
        private set
    var vy: Double = 0.0
        private set

    private val p = Array(4) { i -> DoubleArray(4) { j -> if (i == j) if (i < 2) 1.0 else 4.0 else 0.0 } }

    fun predict(dtRaw: Double) {
        val dt = dtRaw.coerceIn(0.0, 1.25)
        if (dt <= 0.0) return
        x += vx * dt
        y += vy * dt

        // F * P * F^T for constant velocity motion.
        val f = arrayOf(
            doubleArrayOf(1.0, 0.0, dt, 0.0),
            doubleArrayOf(0.0, 1.0, 0.0, dt),
            doubleArrayOf(0.0, 0.0, 1.0, 0.0),
            doubleArrayOf(0.0, 0.0, 0.0, 1.0)
        )
        val fp = Array(4) { i -> DoubleArray(4) { j -> (0..3).sumOf { k -> f[i][k] * p[k][j] } } }
        val next = Array(4) { i -> DoubleArray(4) { j -> (0..3).sumOf { k -> fp[i][k] * f[j][k] } } }
        val q = 0.18 * dt * dt
        next[0][0] += q
        next[1][1] += q
        next[2][2] += 0.45 * dt
        next[3][3] += 0.45 * dt
        for (i in 0..3) for (j in 0..3) p[i][j] = next[i][j]
        clampState()
    }

    fun correct(mx: Double, my: Double, confidence: Double) {
        val noise = (1.35 - confidence.coerceIn(0.0, 1.0)) * 1.8 + 0.18
        correctAxis(0, mx, noise)
        correctAxis(1, my, noise)
        clampState()
    }

    private fun correctAxis(axis: Int, measurement: Double, noise: Double) {
        val s = p[axis][axis] + noise
        if (s <= 1e-9) return
        val k = DoubleArray(4) { p[it][axis] / s }
        val residual = measurement - if (axis == 0) x else y
        x += k[0] * residual
        y += k[1] * residual
        vx += k[2] * residual
        vy += k[3] * residual
        val row = p[axis].copyOf()
        for (i in 0..3) for (j in 0..3) p[i][j] -= k[i] * row[j]
    }

    fun freeze() {
        vx = 0.0
        vy = 0.0
        p[2][2] = 0.25
        p[3][3] = 0.25
    }

    private fun clampState() {
        x = x.coerceIn(-1.0, 19.0)
        y = y.coerceIn(-1.0, 33.0)
        vx = vx.coerceIn(-3.5, 3.5)
        vy = vy.coerceIn(-3.5, 3.5)
    }
}
