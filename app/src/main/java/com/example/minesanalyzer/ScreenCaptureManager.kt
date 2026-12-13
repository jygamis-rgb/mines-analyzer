package com.example.minesanalyzer

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ScreenCaptureManager(
    private val context: Context,
    private val onCroppedFrame: (Bitmap) -> Unit,
    private val onProjectionStopped: () -> Unit
) {
    private val projectionManager =
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val isCapturing = AtomicBoolean(false)
    private val cropRectRef = AtomicReference(Rect(0, 0, 0, 0))

    @Volatile
    private var lastFrameTimestampMs: Long = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCapture()
            onProjectionStopped()
        }
    }

    fun updateCropRect(rect: Rect) {
        cropRectRef.set(Rect(rect))
    }

    fun isRunning(): Boolean = isCapturing.get()

    fun startCapture(resultCode: Int, resultData: Intent): Boolean {
        if (isCapturing.get()) return true

        val projection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (e: SecurityException) {
            return false
        } ?: return false

        val (screenWidth, screenHeight, densityDpi) = getDisplayMetrics()
        if (screenWidth <= 0 || screenHeight <= 0) {
            projection.stop()
            return false
        }

        val thread = HandlerThread("MinesScreenCaptureThread").apply { start() }
        val handler = Handler(thread.looper)

        captureThread = thread
        captureHandler = handler
        mediaProjection = projection

        projection.registerCallback(projectionCallback, handler)

        val reader = ImageReader.newInstance(
            screenWidth,
            screenHeight,
            PixelFormat.RGBA_8888,
            2
        )
        imageReader = reader

        reader.setOnImageAvailableListener({ imgReader ->
            val image = imgReader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastFrameTimestampMs < FRAME_INTERVAL_MS) {
                    return@setOnImageAvailableListener
                }

                val crop = cropRectRef.get()
                if (crop.width() < MIN_GRID_SIZE_PX || crop.height() < MIN_GRID_SIZE_PX) {
                    return@setOnImageAvailableListener
                }

                lastFrameTimestampMs = now
                val croppedBitmap = imageToCroppedBitmap(image, crop)
                if (croppedBitmap != null) {
                    onCroppedFrame(croppedBitmap)
                }
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "MinesAnalyzerDisplay",
            screenWidth,
            screenHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        isCapturing.set(true)
        return true
    }

    fun stopCapture() {
        isCapturing.set(false)
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
    }

    private fun imageToCroppedBitmap(image: android.media.Image, targetRect: Rect): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width

        val fullWidth = image.width + rowPadding / pixelStride
        val fullBitmap = Bitmap.createBitmap(
            fullWidth,
            image.height,
            Bitmap.Config.ARGB_8888
        )

        return try {
            buffer.rewind()
            fullBitmap.copyPixelsFromBuffer(buffer)

            val left = targetRect.left.coerceIn(0, image.width - 1)
            val top = targetRect.top.coerceIn(0, image.height - 1)
            val right = targetRect.right.coerceIn(left + 1, image.width)
            val bottom = targetRect.bottom.coerceIn(top + 1, image.height)

            val cropW = right - left
            val cropH = bottom - top
            if (cropW < MIN_GRID_SIZE_PX || cropH < MIN_GRID_SIZE_PX) {
                null
            } else {
                Bitmap.createBitmap(fullBitmap, left, top, cropW, cropH)
            }
        } catch (_: Exception) {
            null
        } finally {
            fullBitmap.recycle()
        }
    }

    private fun getDisplayMetrics(): Triple<Int, Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            val density = context.resources.configuration.densityDpi
            Triple(bounds.width(), bounds.height(), density)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 500L
        private const val MIN_GRID_SIZE_PX = 50
    }
}
