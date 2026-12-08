package com.aiplayer.companion

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean

/** User-approved screen capture. Frames are processed on-device and are never uploaded. */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var worker: HandlerThread? = null
    private var handler: Handler? = null
    private val processing = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_STICKY
        CrMode.current = try {
            CrRunMode.valueOf(intent?.getStringExtra(EXTRA_MODE) ?: CrRunMode.PLAY.name)
        } catch (_: Exception) {
            CrRunMode.PLAY
        }
        createNotificationChannel()
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Ai-Player فعال است")
            .setContentText(if (CrMode.learning) "فقط یادگیری از مشاهده؛ هیچ لمسی انجام نمی‌شود" else "تحلیل محلی بازی؛ برای توقف برنامه را باز کنید")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIFICATION_ID, notification)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                   else intent?.getParcelableExtra(EXTRA_DATA)
        if (resultCode != Activity.RESULT_OK || data == null) {
            AdviceLog.error("اجازهٔ ضبط صفحه داده نشد")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            startCapture()
            running = true
            if (CrMode.learning) AutoTouchService.setLearningBadge(true, "در حال یادگیری")
            AdviceLog.info(if (CrMode.learning) "یادگیری فعال شد؛ بازی کن یا ویدئو را پخش کن (هیچ لمسی انجام نمی‌شود)" else "تصویر زنده فعال شد؛ منتظر ورود به نبرد کلش رویال")
        } catch (e: Exception) {
            AdviceLog.error("شروع دریافت تصویر ناموفق بود: ${e.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        val density = metrics.densityDpi
        // The bot reads the screen at about 720 pixels wide (the size its models were made for) instead of the full 1080:
        // far fewer pixels to copy and average each frame. Everything it computes is relative to the frame size and every
        // touch is a fraction of the real screen, so nothing else changes. The learning modes keep the full size.
        if (CrMode.current == CrRunMode.PLAY && width > 760) {
            val k = 720f / width
            width = 720
            height = Math.round(height * k / 2f) * 2
        }
        worker = HandlerThread("AiPlayerFrames").also { it.start() }
        handler = Handler(worker!!.looper)
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader!!.setOnImageAvailableListener({ source ->
            val image = try { source.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            if (!processing.compareAndSet(false, true)) { image.close(); return@setOnImageAvailableListener }
            try {
                val bitmap = image.toBitmap()
                image.close()
                handler?.post {
                    try {
                        if (CrMode.current == CrRunMode.RECORD) {
                            if (running) CrRecorder.add(this@ScreenCaptureService, bitmap)
                        } else if (CrMode.learning) {
                            CrObserver.observe(bitmap, CrMode.current)
                        } else if (CrBot.enabled) {
                            if (running && CrRecorder.botGames) CrRecorder.add(this@ScreenCaptureService, bitmap, true)
                            val action = CrBot.decide(bitmap)
                            if (action != null && action !is GameAction.Wait) CrRecorder.note(action.toString())
                            if (action != null && action !is GameAction.Wait) {
                                if (!AutoTouchService.perform(action)) {
                                    if (action is GameAction.Tap && action.cardSelection) CrBot.onCardSelectionCompleted(false)
                                    else CrBot.onPlacementCompleted(false)
                                    AdviceLog.error("لمس اجرا نشد؛ سرویس لمس را بررسی کن")
                                }
                            }
                        }
                    } catch (e: Exception) {
                        AdviceLog.error("خطا در تحلیل فریم: ${e.message}")
                    } finally {
                        bitmap.recycle()
                        processing.set(false)
                    }
                } ?: run { bitmap.recycle(); processing.set(false) }
            } catch (e: Exception) {
                image.close()
                processing.set(false)
                AdviceLog.error("خطا در دریافت تصویر: ${e.message}")
            }
        }, handler)
        // Android 14+ requires a callback to be registered before creating the virtual display.
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)
        display = projection?.createVirtualDisplay(
            "AiPlayerCapture", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, handler
        )
        if (display == null) throw IllegalStateException("ساخت نمایشگر مجازی ناموفق بود")
    }

    private fun Image.toBitmap(): Bitmap {
        val plane = planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        if (rowPadding == 0) {
            val direct = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            direct.copyPixelsFromBuffer(plane.buffer)
            return direct
        }
        val padded = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer)
        val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
        padded.recycle()
        return cropped
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Ai-Player screen analysis", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        running = false
        CrObserver.stop()
        CrRecorder.stop()
        AutoTouchService.setLearningBadge(false, "")
        CrMode.current = CrRunMode.PLAY
        CrBot.enabled = false
        CrBot.cancelPendingTouch()
        CrBot.resetSession()
        display?.release(); display = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
        worker?.quitSafely(); worker = null; handler = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        AdviceLog.info("اتصال به بازی متوقف شد")
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.aiplayer.companion.STOP_CAPTURE"
        const val EXTRA_RESULT = "capture_result"
        const val EXTRA_DATA = "capture_data"
        const val EXTRA_MODE = "capture_mode"
        /** True while the capture service runs (for the buttons). */
        @Volatile var running: Boolean = false
        private const val CHANNEL = "ai_player_capture"
        private const val NOTIFICATION_ID = 701
    }
}
