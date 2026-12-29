package com.edusing.chamcongtvbox.service.remote

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.edusing.chamcongtvbox.R
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Dịch vụ chiếu toàn bộ màn hình màu HD (`MediaProjection` + `VirtualDisplay` + `ImageReader`)
 * tương thích đầy đủ từ Android 7.0 đến Android 15 (`API 24–35`), hỗ trợ mọi dòng TV Box.
 */
class TvScreenMirrorService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameLock = Any()
    private val seqCounter = AtomicLong(0L)
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var latestBitmap: Bitmap? = null
    private var physWidth: Int = 1280
    private var physHeight: Int = 720

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            releaseProjection()
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (instance == null) {
                completeEmergencyForegroundContractBeforeStop()
            }
            releaseProjection()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val resultData = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java) }
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            completeEmergencyForegroundContractBeforeStop()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundSafe()) {
            completeEmergencyForegroundContractBeforeStop()
            stopSelf()
            return START_NOT_STICKY
        }
        val ok = setupProjection(resultCode, resultData)
        if (!ok) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        } else {
            instance = this
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        releaseProjection()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        releaseProjection()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        releaseProjection()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun setupProjection(resultCode: Int, data: Intent): Boolean = runCatching {
        releaseProjection()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return false
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val dm = resources.displayMetrics
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val b = wm.maximumWindowMetrics.bounds
            physWidth = b.width().takeIf { it > 0 } ?: dm.widthPixels
            physHeight = b.height().takeIf { it > 0 } ?: dm.heightPixels
        } else {
            @Suppress("DEPRECATION")
            val real = android.util.DisplayMetrics().also { wm?.defaultDisplay?.getRealMetrics(it) }
            physWidth = real.widthPixels.takeIf { it > 0 } ?: dm.widthPixels.coerceAtLeast(1280)
            physHeight = real.heightPixels.takeIf { it > 0 } ?: dm.heightPixels.coerceAtLeast(720)
        }
        val (capW, capH) = ScreenCoordMath.computeScaledSize(physWidth, physHeight, 1280)
        val density = dm.densityDpi.coerceAtLeast(160)
        val mp = mpm.getMediaProjection(resultCode, data) ?: return false
        mp.registerCallback(projectionCallback, mainHandler)
        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        val vd = mp.createVirtualDisplay(
            "AppTVBoxWebMirror",
            capW,
            capH,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler,
        )
        mediaProjection = mp
        imageReader = reader
        virtualDisplay = vd
        true
    }.getOrDefault(false)

    fun captureFrame(maxWidth: Int, jpegQuality: Int, activePackage: String): CapturedScreenFrame? = synchronized(frameLock) {
        val reader = imageReader ?: return null
        runCatching {
            reader.acquireLatestImage()?.use { img ->
                val plane = img.planes.firstOrNull() ?: return@use
                val pixelStride = plane.pixelStride.coerceAtLeast(4)
                val rowStride = plane.rowStride
                val rowPadding = (rowStride - pixelStride * img.width).coerceAtLeast(0)
                val paddedW = img.width + rowPadding / pixelStride
                var temp: Bitmap? = null
                try {
                    val allocated = Bitmap.createBitmap(paddedW, img.height, Bitmap.Config.ARGB_8888)
                    temp = allocated
                    plane.buffer.rewind()
                    allocated.copyPixelsFromBuffer(plane.buffer)
                    val clean = if (paddedW != img.width) {
                        Bitmap.createBitmap(allocated, 0, 0, img.width, img.height).also {
                            runCatching { allocated.recycle() }
                            temp = null
                        }
                    } else {
                        temp = null
                        allocated
                    }
                    latestBitmap?.let { old -> runCatching { old.recycle() } }
                    latestBitmap = clean
                } catch (_: Throwable) {
                    runCatching { temp?.recycle() }
                }
            }
        }
        val snap = latestBitmap ?: return null
        val (outW, outH) = ScreenCoordMath.computeScaledSize(snap.width, snap.height, maxWidth)
        var scaled: Bitmap? = null
        return try {
            val target = if (outW != snap.width || outH != snap.height) {
                Bitmap.createScaledBitmap(snap, outW, outH, true).also { scaled = it }
            } else {
                snap
            }
            val out = ByteArrayOutputStream(56_000)
            target.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 92), out)
            CapturedScreenFrame(
                jpegBytes = out.toByteArray(),
                source = ScreenCaptureSource.MEDIA_PROJECTION,
                screenWidth = physWidth,
                screenHeight = physHeight,
                imageWidth = outW,
                imageHeight = outH,
                activePackage = activePackage,
                capturedAtMs = System.currentTimeMillis(),
                frameSeq = seqCounter.incrementAndGet(),
            )
        } catch (_: Throwable) {
            null
        } finally {
            val s = scaled
            if (s != null && s !== snap) {
                runCatching { s.recycle() }
            }
        }
    }

    private fun releaseProjection() {
        synchronized(frameLock) {
            runCatching { virtualDisplay?.release() }; virtualDisplay = null
            runCatching { imageReader?.close() }; imageReader = null
            latestBitmap?.recycle(); latestBitmap = null
        }
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    private fun buildMirrorNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Đang chiếu màn hình TV Box qua LAN")
        .setContentText("Quản trị viên đang xem & điều khiển màn hình trực tiếp")
        .setSmallIcon(R.drawable.brand_logo)
        .setOngoing(true)
        .setSilent(true)
        .build()

    private fun completeEmergencyForegroundContractBeforeStop() {
        runCatching {
            val notif = buildMirrorNotification()
            startForeground(NOTIF_ID, notif)
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun startForegroundSafe(): Boolean = try {
        val notif = buildMirrorNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Chiếu màn hình quản trị LAN", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "chamcong_tvbox_mirror"
        private const val NOTIF_ID = 1009
        private const val ACTION_START = "com.edusing.chamcongtvbox.MIRROR_START"
        private const val ACTION_STOP = "com.edusing.chamcongtvbox.MIRROR_STOP"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"

        @Volatile
        var instance: TvScreenMirrorService? = null
            private set

        val isActive: Boolean get() = instance != null

        fun start(context: Context, resultCode: Int, data: Intent) {
            if (resultCode != Activity.RESULT_OK) return
            val i = Intent(context.applicationContext, TvScreenMirrorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            runCatching { ContextCompat.startForegroundService(context.applicationContext, i) }
        }

        fun stop(context: Context) {
            if (instance == null) return
            val i = Intent(context.applicationContext, TvScreenMirrorService::class.java).apply { action = ACTION_STOP }
            runCatching { context.applicationContext.startService(i) }
        }
    }
}
