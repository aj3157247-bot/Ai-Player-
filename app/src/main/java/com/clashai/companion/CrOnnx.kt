package com.aiplayer.companion

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One ONNX model that takes a uint8 NHWC RGB batch (as all models of the Clash Royale pipeline do). */
class CrModel(private val env: OrtEnvironment, bytes: ByteArray) {
    private val session: OrtSession
    private val inName: String
    val inH: Int
    val inW: Int

    init {
        // XNNPACK runs the convolutions much faster on phone CPUs. If this build of the runtime has no XNNPACK (or the model
        // does not load with it) the plain CPU session is used, exactly as before.
        var created: OrtSession? = null
        try {
            val fast = OrtSession.SessionOptions()
            fast.setIntraOpNumThreads(4)
            fast.addXnnpack(mapOf("intra_op_num_threads" to "4"))
            created = env.createSession(bytes, fast)
        } catch (_: Throwable) {
            created = null
        }
        if (created == null) {
            val opts = OrtSession.SessionOptions()
            opts.setIntraOpNumThreads(4)
            created = env.createSession(bytes, opts)
        }
        session = created!!
        inName = session.inputNames.iterator().next()
        val shape = (session.inputInfo[inName]!!.info as TensorInfo).shape
        inH = shape[1].toInt()
        inW = shape[2].toInt()
    }

    /** Runs a batch of n images of h x w; returns the first output, flat, and its shape. */
    fun run(data: ByteArray, n: Int, h: Int, w: Int): Pair<FloatArray, LongArray> {
        val buf = ByteBuffer.allocateDirect(data.size).order(ByteOrder.nativeOrder())
        buf.put(data)
        buf.rewind()
        val tensor = OnnxTensor.createTensor(env, buf, longArrayOf(n.toLong(), h.toLong(), w.toLong(), 3L), OnnxJavaType.UINT8)
        try {
            val result = session.run(mapOf(inName to tensor))
            try {
                val out = result.get(0) as OnnxTensor
                val fb = out.floatBuffer
                val arr = FloatArray(fb.remaining())
                fb.get(arr)
                return Pair(arr, out.info.shape)
            } finally {
                result.close()
            }
        } finally {
            tensor.close()
        }
    }
}

/** Small image helpers on ARGB pixel arrays. */
object CrImg {
    /**
     * The device rectangle [l,r) x [t,b) averaged down (or sampled up) to w x h pixels, as RGB bytes.
     * Pixels outside the screen repeat the nearest edge pixel.
     */
    fun sample(px: IntArray, sw: Int, sh: Int, l: Float, t: Float, r: Float, b: Float, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 3)
        val cw = (r - l) / w
        val ch = (b - t) / h
        for (oy in 0 until h) {
            val y0 = t + oy * ch
            val iy0 = Math.floor(y0.toDouble()).toInt()
            val iy1 = Math.max(iy0 + 1, Math.ceil((y0 + ch).toDouble()).toInt())
            for (ox in 0 until w) {
                val x0 = l + ox * cw
                val ix0 = Math.floor(x0.toDouble()).toInt()
                val ix1 = Math.max(ix0 + 1, Math.ceil((x0 + cw).toDouble()).toInt())
                var sr = 0
                var sg = 0
                var sb = 0
                var n = 0
                var y = iy0
                while (y < iy1) {
                    val yy = if (y < 0) 0 else if (y >= sh) sh - 1 else y
                    var x = ix0
                    while (x < ix1) {
                        val xx = if (x < 0) 0 else if (x >= sw) sw - 1 else x
                        val p = px[yy * sw + xx]
                        sr += (p shr 16) and 255
                        sg += (p shr 8) and 255
                        sb += p and 255
                        n++
                        x++
                    }
                    y++
                }
                val o = (oy * w + ox) * 3
                out[o] = (sr / n).toByte()
                out[o + 1] = (sg / n).toByte()
                out[o + 2] = (sb / n).toByte()
            }
        }
        return out
    }

    /** Bilinear resize of an RGB image (half-pixel centres, like OpenCV's INTER_LINEAR). */
    fun resize(src: ByteArray, sw: Int, sh: Int, dw: Int, dh: Int): ByteArray {
        if (sw == dw && sh == dh) return src
        val out = ByteArray(dw * dh * 3)
        val fx = sw.toFloat() / dw
        val fy = sh.toFloat() / dh
        for (y in 0 until dh) {
            var sy = (y + 0.5f) * fy - 0.5f
            if (sy < 0f) sy = 0f
            val y0 = Math.min(sy.toInt(), sh - 1)
            val y1 = Math.min(y0 + 1, sh - 1)
            val wy = sy - y0
            for (x in 0 until dw) {
                var sx = (x + 0.5f) * fx - 0.5f
                if (sx < 0f) sx = 0f
                val x0 = Math.min(sx.toInt(), sw - 1)
                val x1 = Math.min(x0 + 1, sw - 1)
                val wx = sx - x0
                for (c in 0 until 3) {
                    val a = (src[(y0 * sw + x0) * 3 + c].toInt() and 255).toFloat()
                    val b = (src[(y0 * sw + x1) * 3 + c].toInt() and 255).toFloat()
                    val cc = (src[(y1 * sw + x0) * 3 + c].toInt() and 255).toFloat()
                    val d = (src[(y1 * sw + x1) * 3 + c].toInt() and 255).toFloat()
                    val v = (a * (1 - wx) + b * wx) * (1 - wy) + (cc * (1 - wx) + d * wx) * wy
                    out[(y * dw + x) * 3 + c] = (v + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }
}
