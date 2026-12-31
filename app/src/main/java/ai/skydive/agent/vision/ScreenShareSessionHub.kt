package ai.skydive.agent.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import ai.skydive.agent.service.McpState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Thread-safe singleton managing a single MediaProjection + VirtualDisplay + ImageReader session
 * for Zero-Shizuku Direct Screen Vision & OCR on Android 14–17 (single createVirtualDisplay rule).
 */
object ScreenShareSessionHub {

    private const val MAX_CAPTURE_WIDTH = 1080
    private const val MIN_CAPTURE_DIM = 320
    private const val FRAME_MIN_INTERVAL_MS = 300L
    private const val CACHE_FILENAME = "tomodachi_projection_shot.jpg"

    private val lock = Any()
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var captureWidth: Int = 720
    private var captureHeight: Int = 1280
    private var lastFrameAtMs: Long = 0L
    private var onStoppedCallback: (() -> Unit)? = null

    @Volatile
    private var latestJpegBytes: ByteArray? = null

    @Volatile
    private var latestDims: Pair<Int, Int> = 0 to 0

    fun isActive(): Boolean = _active.value

    fun attach(
        context: Context,
        projection: MediaProjection,
        onStopped: () -> Unit = {}
    ): Boolean {
        val (width, height, densityDpi) = computeCaptureGeometry(context)
        val callbackToRegister = object : MediaProjection.Callback() {
            override fun onStop() {
                cleanupInternal(notifyStopCallback = true)
            }
        }

        synchronized(lock) {
            cleanupLocked(stopProjection = true, notifyStopCallback = false)

            captureWidth = width
            captureHeight = height
            lastFrameAtMs = 0L
            latestJpegBytes = null
            latestDims = width to height
            onStoppedCallback = onStopped
            mediaProjection = projection
            projectionCallback = callbackToRegister

            // Android 14+ (API 34–36) requires registerCallback() BEFORE createVirtualDisplay().
            val cbOk = runCatching {
                projection.registerCallback(callbackToRegister, Handler(Looper.getMainLooper()))
                true
            }.getOrDefault(false)
            if (!cbOk) {
                cleanupLocked(stopProjection = true, notifyStopCallback = false)
                return false
            }

            val thread = HandlerThread("TomodachiScreenShare").apply { start() }
            val handler = Handler(thread.looper)
            handlerThread = thread

            val reader = runCatching {
                ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            }.getOrNull()
            if (reader == null) {
                cleanupLocked(stopProjection = true, notifyStopCallback = false)
                return false
            }
            imageReader = reader

            reader.setOnImageAvailableListener({ r ->
                val now = SystemClock.elapsedRealtime()
                synchronized(lock) {
                    if (imageReader !== r) return@synchronized
                    if (now - lastFrameAtMs < FRAME_MIN_INTERVAL_MS && latestJpegBytes != null) {
                        runCatching { r.acquireLatestImage()?.close() }
                        return@synchronized
                    }
                    grabFreshFrameLocked(quality = 82, updateTimestamp = true)
                }
            }, handler)

            val display = runCatching {
                projection.createVirtualDisplay(
                    "TomodachiLiveScreen",
                    width,
                    height,
                    densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    handler
                )
            }.getOrNull()

            if (display == null) {
                cleanupLocked(stopProjection = true, notifyStopCallback = false)
                return false
            }

            virtualDisplay = display
            _active.value = true
            McpState.setScreenShareActive(true)
            return true
        }
    }

    fun captureJpegBytes(quality: Int = 84): ByteArray? = synchronized(lock) {
        if (!_active.value) return null
        // Always attempt to pull the newest frame; Android returns null when screen pixels are static,
        // in which case returning latestJpegBytes preserves the exact current screen image.
        grabFreshFrameLocked(quality = quality, updateTimestamp = false) ?: latestJpegBytes
    }

    fun captureJpegFile(context: Context, quality: Int = 84): Pair<File, Pair<Int, Int>>? {
        val bytes = captureJpegBytes(quality) ?: return null
        val dims = latestDims.takeIf { it.first > 0 && it.second > 0 } ?: (captureWidth to captureHeight)
        return runCatching {
            val tmp = File(context.cacheDir, "$CACHE_FILENAME.tmp")
            val dest = File(context.cacheDir, CACHE_FILENAME)
            FileOutputStream(tmp).use { it.write(bytes) }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            dest to dims
        }.getOrNull()
    }

    fun purgeCachedFrame() {
        synchronized(lock) {
            latestJpegBytes = null
        }
    }

    fun stop() {
        cleanupInternal(notifyStopCallback = false)
    }

    private fun cleanupInternal(notifyStopCallback: Boolean) {
        val cb = synchronized(lock) {
            cleanupLocked(stopProjection = true, notifyStopCallback = notifyStopCallback)
        }
        cb?.invoke()
    }

    private fun cleanupLocked(stopProjection: Boolean, notifyStopCallback: Boolean): (() -> Unit)? {
        val oldProjection = mediaProjection
        val oldCallback = projectionCallback
        val oldDisplay = virtualDisplay
        val oldReader = imageReader
        val oldThread = handlerThread
        val oldStopped = if (notifyStopCallback) onStoppedCallback else null

        mediaProjection = null
        projectionCallback = null
        virtualDisplay = null
        imageReader = null
        handlerThread = null
        onStoppedCallback = null
        latestJpegBytes = null
        latestDims = 0 to 0

        if (_active.value) {
            _active.value = false
        }
        McpState.setScreenShareActive(false)

        runCatching { oldReader?.setOnImageAvailableListener(null, null) }
        runCatching { oldDisplay?.release() }
        runCatching { oldReader?.close() }
        if (oldCallback != null && oldProjection != null) {
            runCatching { oldProjection.unregisterCallback(oldCallback) }
        }
        if (stopProjection && oldProjection != null) {
            runCatching { oldProjection.stop() }
        }
        runCatching { oldThread?.quitSafely() }
        return oldStopped
    }

    private fun grabFreshFrameLocked(quality: Int, updateTimestamp: Boolean): ByteArray? {
        val reader = imageReader ?: return null
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        var rawBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width.coerceAtLeast(1)
            val height = image.height.coerceAtLeast(1)
            if (pixelStride <= 0) return null

            val rowPadding = (rowStride - pixelStride * width).coerceAtLeast(0)
            val paddedWidth = width + rowPadding / pixelStride
            rawBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            rawBitmap.copyPixelsFromBuffer(buffer)

            val finalBitmap = if (paddedWidth > width) {
                croppedBitmap = Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
                croppedBitmap
            } else {
                rawBitmap
            }

            val out = ByteArrayOutputStream(48 * 1024)
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(35, 92), out)
            val bytes = out.toByteArray()
            if (bytes.size > 256) {
                latestJpegBytes = bytes
                latestDims = width to height
                if (updateTimestamp) {
                    lastFrameAtMs = SystemClock.elapsedRealtime()
                }
                bytes
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { image.close() }
            if (croppedBitmap != null && croppedBitmap !== rawBitmap) {
                runCatching { croppedBitmap.recycle() }
            }
            runCatching { rawBitmap?.recycle() }
        }
    }

    private fun computeCaptureGeometry(context: Context): Triple<Int, Int, Int> {
        val dm = context.resources.displayMetrics
        val rawW = dm.widthPixels.coerceAtLeast(MIN_CAPTURE_DIM)
        val rawH = dm.heightPixels.coerceAtLeast(MIN_CAPTURE_DIM)
        val dpi = dm.densityDpi.coerceAtLeast(120)
        val scale = if (rawW > MAX_CAPTURE_WIDTH) MAX_CAPTURE_WIDTH.toFloat() / rawW.toFloat() else 1f
        val scaledW = ((rawW * scale).toInt().coerceAtLeast(MIN_CAPTURE_DIM)) and 1.inv()
        val scaledH = ((rawH * scale).toInt().coerceAtLeast(MIN_CAPTURE_DIM)) and 1.inv()
        return Triple(scaledW, scaledH, dpi)
    }
}
