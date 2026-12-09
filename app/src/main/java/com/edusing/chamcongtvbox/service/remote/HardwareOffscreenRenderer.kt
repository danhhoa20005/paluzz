package com.edusing.chamcongtvbox.service.remote

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.media.ImageReader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi

/**
 * Bộ kết xuất GPU ngoài màn hình (`HardwareRenderer` + `RenderNode` + `ImageReader`, Android 10+):
 * giúp chụp sắc nét cả các lớp `RenderNode` của hộp thoại Compose (`Dialog`/`Popup`) và hoạt động ổn định
 * ngay cả khi Android TV Box chạy không cắm dây HDMI hoặc màn hình TV đang tắt.
 */
internal object HardwareOffscreenRenderer {

    @RequiresApi(Build.VERSION_CODES.Q)
    fun renderWindows(windows: List<View>, baseLoc: IntArray, srcW: Int, srcH: Int, outW: Int, outH: Int): Bitmap? {
        val reader = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 1)
        val renderer = HardwareRenderer()
        val node = RenderNode("AppTvWebCapture")
        return try {
            node.setPosition(0, 0, outW, outH)
            val rc = node.beginRecording(outW, outH)
            rc.scale(outW.toFloat() / srcW.toFloat(), outH.toFloat() / srcH.toFloat())
            rc.drawColor(Color.rgb(242, 247, 255))
            val loc = IntArray(2)
            windows.forEachIndexed { idx, win ->
                if (idx == 1) rc.drawColor(Color.argb(88, 8, 31, 61))
                win.getLocationOnScreen(loc)
                rc.save()
                rc.translate((loc[0] - baseLoc[0]).toFloat(), (loc[1] - baseLoc[1]).toFloat())
                win.draw(rc)
                rc.restore()
            }
            node.endRecording()
            renderer.setSurface(reader.surface)
            renderer.setContentRoot(node)
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            reader.acquireLatestImage()?.use { img ->
                val plane = img.planes.firstOrNull() ?: return null
                val ps = plane.pixelStride.coerceAtLeast(4)
                val padW = img.width + ((plane.rowStride - ps * img.width).coerceAtLeast(0) / ps)
                val tmp = Bitmap.createBitmap(padW, img.height, Bitmap.Config.ARGB_8888)
                plane.buffer.rewind()
                tmp.copyPixelsFromBuffer(plane.buffer)
                if (padW != img.width) Bitmap.createBitmap(tmp, 0, 0, img.width, img.height).also { tmp.recycle() } else tmp
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { renderer.destroy() }
            runCatching { node.discardDisplayList() }
            runCatching { reader.close() }
        }
    }
}
