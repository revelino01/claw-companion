package ai.openclaw.companion.service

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
import android.os.Process
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Low-latency warm screen capture manager with Android 14+ compliant idle pause/resume.
 *
 * Creates [VirtualDisplay] **once** per [MediaProjection] session (Android 14+ forbids calling
 * `createVirtualDisplay()` more than once on the same token). When idle for [idleTimeoutMs],
 * detaches the surface via `virtualDisplay.setSurface(null)`, closes [ImageReader], and frees
 * frame byte buffers so GPU mirroring and idle RAM drop to zero. On the next capture request,
 * resumes via `virtualDisplay.resize(...)` + `virtualDisplay.setSurface(newSurface)` without
 * re-prompting the user.
 */
object ScreenCaptureManager {

    private const val IMAGE_READER_MAX_IMAGES = 3
    private const val BUFFER_SLOT_COUNT = 3
    const val DEFAULT_IDLE_TIMEOUT_MS = 10_000L

    data class ScreenDims(
        val width: Int,
        val height: Int,
        val densityDpi: Int
    )

    class FrameSlot(val index: Int) {
        var data: ByteArray = ByteArray(0)
        var seq: Long = 0L
        var width: Int = 0
        var height: Int = 0
        var nativeWidth: Int = 0
        var nativeHeight: Int = 0
        var rowStride: Int = 0
        var pixelStride: Int = 4
        var byteLength: Int = 0
        var timestampNs: Long = 0L
        var refCount: Int = 0
    }

    class FrameLease internal constructor(val slot: FrameSlot) : Closeable {
        private var closed = false

        override fun close() {
            frameLock.withLock {
                if (closed) return
                closed = true
                if (slot.index >= 0) {
                    if (slot.refCount > 0) slot.refCount--
                    if (slot.refCount == 0 && !warmFlag) {
                        slot.data = ByteArray(0)
                        slot.byteLength = 0
                        slot.seq = 0L
                    }
                }
            }
        }
    }

    sealed class AcquireResult {
        class Frame(val lease: FrameLease) : AcquireResult()
        data class Unchanged(
            val seq: Long,
            val width: Int,
            val height: Int,
            val nativeWidth: Int,
            val nativeHeight: Int
        ) : AcquireResult()
        object NotGranted : AcquireResult()
        data class Error(val message: String) : AcquireResult()
    }

    @Volatile
    var mediaProjection: MediaProjection? = null
        private set

    @Volatile
    var isGranted: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var warmFlag: Boolean = false

    @Volatile
    var configuredWidth: Int = 0
        private set

    @Volatile
    var configuredHeight: Int = 0
        private set

    @Volatile
    var idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS
        private set

    @Volatile
    private var vdWidth: Int = 0

    @Volatile
    private var vdHeight: Int = 0

    @Volatile
    private var vdDensityDpi: Int = 0

    @Volatile
    private var currentNativeWidth: Int = 0

    @Volatile
    private var currentNativeHeight: Int = 0

    private val lifecycleLock = Any()
    private val frameLock = ReentrantLock()
    private val frameReady = frameLock.newCondition()
    private val seqCounter = AtomicLong(0L)
    private val displayGen = AtomicLong(0L)
    private val activePushCount = AtomicInteger(0)

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    private val slots = Array(BUFFER_SLOT_COUNT) { FrameSlot(it) }
    private var latestSlotIndex: Int = -1
    private var overflowLatest: FrameSlot? = null

    // Permission result (consumed once on API 34+)
    private var pendingResultCode: Int = 0
    private var pendingResultData: Intent? = null

    private val idleReleaseRunnable = Runnable {
        synchronized(lifecycleLock) {
            if (activePushCount.get() == 0) {
                pauseVirtualDisplayLocked()
            }
        }
        frameLock.withLock {
            frameReady.signalAll()
        }
    }

    private val virtualDisplayCallback = object : VirtualDisplay.Callback() {
        override fun onStopped() {
            synchronized(lifecycleLock) {
                pauseVirtualDisplayLocked()
                virtualDisplay = null
                vdWidth = 0
                vdHeight = 0
                vdDensityDpi = 0
            }
            frameLock.withLock {
                frameReady.signalAll()
            }
        }
    }

    fun isWarm(): Boolean = warmFlag

    fun latestSeq(): Long = seqCounter.get()

    fun activeWidth(): Int = vdWidth

    fun activeHeight(): Int = vdHeight

    fun beginPushSession() {
        synchronized(lifecycleLock) {
            activePushCount.incrementAndGet()
            captureHandler?.removeCallbacks(idleReleaseRunnable)
        }
    }

    fun endPushSession() {
        synchronized(lifecycleLock) {
            val rem = activePushCount.decrementAndGet()
            if (rem <= 0) {
                activePushCount.set(0)
                touchIdleTimerLocked()
            }
        }
    }

    fun setPermissionResult(code: Int, data: Intent) {
        synchronized(lifecycleLock) {
            // Release any prior MediaProjection so a re-grant takes effect cleanly
            destroyVirtualDisplayLocked()
            try { mediaProjection?.stop() } catch (_: Exception) {}
            mediaProjection = null

            pendingResultCode = code
            pendingResultData = data
            isGranted = true
            lastError = null
        }
    }

    /**
     * Configure default capture dimensions and idle auto-pause timeout.
     * Pass 0 for width/height to use native resolution (or preserve aspect ratio
     * when only one dimension is specified).
     */
    fun configure(width: Int = 0, height: Int = 0, idleTimeoutMs: Long? = null) {
        synchronized(lifecycleLock) {
            configuredWidth = width.coerceAtLeast(0)
            configuredHeight = height.coerceAtLeast(0)
            if (idleTimeoutMs != null) {
                this.idleTimeoutMs = idleTimeoutMs.coerceIn(0L, 3_600_000L)
                if (warmFlag) {
                    touchIdleTimerLocked()
                }
            }
        }
    }

    /**
     * Query full physical display bounds (including system bars) so capture coordinates
     * map cleanly to AccessibilityService gesture coordinates across rotations.
     */
    fun getScreenMetrics(context: Context): ScreenDims {
        val wm = context.getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            ScreenDims(
                width = bounds.width().coerceAtLeast(1),
                height = bounds.height().coerceAtLeast(1),
                densityDpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(1)
            )
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            ScreenDims(
                width = metrics.widthPixels.coerceAtLeast(1),
                height = metrics.heightPixels.coerceAtLeast(1),
                densityDpi = metrics.densityDpi.coerceAtLeast(1)
            )
        }
    }

    fun resolveTargetSize(dims: ScreenDims, reqWidth: Int?, reqHeight: Int?): Pair<Int, Int> {
        val maxDim = maxOf(dims.width, dims.height).coerceAtLeast(1)
        val w = (reqWidth ?: configuredWidth).coerceAtMost(maxDim)
        val h = (reqHeight ?: configuredHeight).coerceAtMost(maxDim)
        return when {
            w > 0 && h > 0 -> Pair(w, h)
            w > 0 -> {
                val scaledH = (dims.height.toLong() * w / dims.width).toInt().coerceIn(1, maxDim)
                Pair(w, scaledH)
            }
            h > 0 -> {
                val scaledW = (dims.width.toLong() * h / dims.height).toInt().coerceIn(1, maxDim)
                Pair(scaledW, h)
            }
            else -> Pair(dims.width, dims.height)
        }
    }

    private fun ensureCaptureHandlerLocked(): Handler {
        val existing = captureHandler
        val thread = captureThread
        if (existing != null && thread != null && thread.isAlive) {
            return existing
        }
        val newThread = HandlerThread("ClawScreenCapture", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        newThread.start()
        val newHandler = Handler(newThread.looper)
        captureThread = newThread
        captureHandler = newHandler
        return newHandler
    }

    private fun touchIdleTimerLocked() {
        val handler = captureHandler ?: return
        handler.removeCallbacks(idleReleaseRunnable)
        if (activePushCount.get() > 0) return
        val timeout = idleTimeoutMs
        if (timeout > 0L) {
            handler.postDelayed(idleReleaseRunnable, timeout)
        }
    }

    fun touchIdleTimer() {
        synchronized(lifecycleLock) {
            touchIdleTimerLocked()
        }
    }

    /**
     * Create MediaProjection once. Promotes the foreground service to include
     * FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION *before* calling getMediaProjection(),
     * as required on Android 14+ (API 34+).
     */
    private fun ensureMediaProjectionLocked(context: Context): MediaProjection? {
        mediaProjection?.let { return it }
        val data = pendingResultData ?: run {
            isGranted = false
            lastError = "No permission result. Call /screenshot/grant first."
            return null
        }
        return try {
            ClawForegroundService.instance?.updateForegroundServiceTypeForMediaProjection()
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val code = pendingResultCode
            pendingResultData = null // Token is single-use on API 34+
            pendingResultCode = 0

            val handler = ensureCaptureHandlerLocked()
            val mp = mpm.getMediaProjection(code, data)
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    synchronized(lifecycleLock) {
                        destroyVirtualDisplayLocked()
                        mediaProjection = null
                        isGranted = false
                    }
                    frameLock.withLock {
                        frameReady.signalAll()
                    }
                    ClawForegroundService.notifyStateChanged(ClawForegroundService.isRunning())
                }
            }, handler)

            mediaProjection = mp
            mp
        } catch (e: Exception) {
            // Token has been consumed or rejected; reflect revoked state accurately
            mediaProjection = null
            isGranted = false
            lastError = "Projection setup failed: ${e.message}"
            ClawForegroundService.notifyStateChanged(ClawForegroundService.isRunning())
            null
        }
    }

    /**
     * Ensures VirtualDisplay + ImageReader are active at (targetW, targetH).
     * Reuses the existing VirtualDisplay across pause/resume and resize so Android 14+
     * single-use createVirtualDisplay() is never called twice on the same MediaProjection.
     *
     * Returns true if freshly created, resumed, or resized; false if already warm; null on failure.
     */
    private fun ensureVirtualDisplay(
        context: Context,
        targetW: Int,
        targetH: Int,
        dims: ScreenDims
    ): Boolean? {
        synchronized(lifecycleLock) {
            val mp = ensureMediaProjectionLocked(context) ?: return null
            val handler = ensureCaptureHandlerLocked()

            currentNativeWidth = dims.width
            currentNativeHeight = dims.height

            val existingVd = virtualDisplay
            val existingReader = imageReader
            if (existingVd != null && existingReader != null && warmFlag &&
                vdWidth == targetW && vdHeight == targetH && vdDensityDpi == dims.densityDpi
            ) {
                touchIdleTimerLocked()
                return false
            }

            var unownedReader: ImageReader? = null
            return try {
                val reader = ImageReader.newInstance(
                    targetW,
                    targetH,
                    PixelFormat.RGBA_8888,
                    IMAGE_READER_MAX_IMAGES
                )
                unownedReader = reader

                // Publish generation, dimensions, and warmFlag *before* attaching the surface
                // so the very first SurfaceFlinger frame can never be dropped or cleared by a race.
                val gen = displayGen.incrementAndGet()
                val sizeChanged = vdWidth != targetW || vdHeight != targetH || vdDensityDpi != dims.densityDpi
                vdWidth = targetW
                vdHeight = targetH
                vdDensityDpi = dims.densityDpi

                frameLock.withLock {
                    latestSlotIndex = -1
                    overflowLatest = null
                    warmFlag = true
                }

                reader.setOnImageAvailableListener({ r -> onImageAvailable(r, gen) }, handler)

                if (existingVd != null) {
                    try {
                        existingVd.surface = null
                        if (sizeChanged) {
                            existingVd.resize(targetW, targetH, dims.densityDpi)
                        }
                        existingVd.surface = reader.surface
                        try {
                            existingReader?.setOnImageAvailableListener(null, null)
                            existingReader?.close()
                        } catch (_: Exception) {}
                        imageReader = reader
                        unownedReader = null
                    } catch (e: Exception) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            // Android 14+ forbids calling createVirtualDisplay() again on the same token
                            throw e
                        }
                        try { existingVd.release() } catch (_: Exception) {}
                        try {
                            existingReader?.setOnImageAvailableListener(null, null)
                            existingReader?.close()
                        } catch (_: Exception) {}
                        virtualDisplay = mp.createVirtualDisplay(
                            "AICompanionCapture",
                            targetW,
                            targetH,
                            dims.densityDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            reader.surface,
                            virtualDisplayCallback,
                            handler
                        )
                        imageReader = reader
                        unownedReader = null
                    }
                } else {
                    virtualDisplay = mp.createVirtualDisplay(
                        "AICompanionCapture",
                        targetW,
                        targetH,
                        dims.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        reader.surface,
                        virtualDisplayCallback,
                        handler
                    )
                    imageReader = reader
                    unownedReader = null
                }

                touchIdleTimerLocked()
                true
            } catch (e: SecurityException) {
                try { unownedReader?.close() } catch (_: Exception) {}
                lastError = "VirtualDisplay permission revoked: ${e.message}"
                destroyVirtualDisplayLocked()
                try { mediaProjection?.stop() } catch (_: Exception) {}
                mediaProjection = null
                isGranted = false
                ClawForegroundService.notifyStateChanged(ClawForegroundService.isRunning())
                null
            } catch (e: Exception) {
                try { unownedReader?.close() } catch (_: Exception) {}
                lastError = "VirtualDisplay setup failed: ${e.message}"
                pauseVirtualDisplayLocked()
                null
            }
        }
    }

    private fun onImageAvailable(reader: ImageReader, gen: Long) {
        if (gen != displayGen.get()) return

        val img: Image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val w = img.width
            val h = img.height
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val totalBytes = rowStride * h
            val tsNs = img.timestamp
            val natW = currentNativeWidth.coerceAtLeast(w)
            val natH = currentNativeHeight.coerceAtLeast(h)

            if (totalBytes <= 0) return

            val targetSlot = frameLock.withLock {
                if (!warmFlag || gen != displayGen.get()) return
                var chosen: FrameSlot? = null
                for (s in slots) {
                    if (s.index != latestSlotIndex && s.refCount == 0) {
                        chosen = s
                        break
                    }
                }
                if (chosen == null) {
                    FrameSlot(-1)
                } else {
                    chosen.refCount = 1 // Pin during copy
                    chosen
                }
            }

            try {
                if (targetSlot.data.size < totalBytes) {
                    targetSlot.data = ByteArray(totalBytes)
                }
                buf.rewind()
                val avail = minOf(buf.remaining(), totalBytes)
                buf.get(targetSlot.data, 0, avail)
                if (avail < totalBytes) {
                    // Some GPU drivers omit trailing row padding on the final scanline;
                    // pad to rowStride * h so clients can safely reshape(h, rowStride / 4, 4).
                    targetSlot.data.fill(0.toByte(), avail, totalBytes)
                }

                val nextSeq = seqCounter.incrementAndGet()
                targetSlot.seq = nextSeq
                targetSlot.width = w
                targetSlot.height = h
                targetSlot.nativeWidth = natW
                targetSlot.nativeHeight = natH
                targetSlot.rowStride = rowStride
                targetSlot.pixelStride = pixelStride
                targetSlot.byteLength = totalBytes
                targetSlot.timestampNs = tsNs

                frameLock.withLock {
                    if (!warmFlag || gen != displayGen.get()) {
                        if (targetSlot.index >= 0) {
                            targetSlot.refCount = 0
                            if (!warmFlag) {
                                targetSlot.data = ByteArray(0)
                                targetSlot.byteLength = 0
                                targetSlot.seq = 0L
                            }
                        }
                        return
                    }
                    if (targetSlot.index >= 0) {
                        targetSlot.refCount = 0
                        latestSlotIndex = targetSlot.index
                        overflowLatest = null
                    } else {
                        overflowLatest = targetSlot
                    }
                    frameReady.signalAll()
                }
            } catch (_: Exception) {
                frameLock.withLock {
                    if (targetSlot.index >= 0 && targetSlot.refCount > 0) {
                        targetSlot.refCount = 0
                    }
                }
            }
        } finally {
            try {
                img.close()
            } catch (_: Exception) {}
        }
    }

    /**
     * Acquire a zero-copy [FrameLease] to the latest RGBA_8888 frame.
     * Caller MUST close the returned lease (e.g. via `.use { ... }`).
     *
     * @param afterSeq If > 0, only returns a frame when `frame.seq > afterSeq`; otherwise
     *                 waits up to [waitTimeoutMs] and returns [AcquireResult.Unchanged].
     *                 Pass 0 to return the cached frame immediately even if static.
     */
    fun acquireFrame(
        context: Context,
        width: Int? = null,
        height: Int? = null,
        afterSeq: Long = 0L,
        waitTimeoutMs: Long = 0L,
        firstFrameTimeoutMs: Long = 3000L
    ): AcquireResult {
        if (!isGranted) {
            lastError = "Screen capture permission not granted. Restart the service in the app to enable."
            return AcquireResult.NotGranted
        }

        val dims = getScreenMetrics(context)
        val (targetW, targetH) = resolveTargetSize(dims, width, height)
        val wasCold = ensureVirtualDisplay(context, targetW, targetH, dims)
            ?: return if (!isGranted) AcquireResult.NotGranted
            else AcquireResult.Error(lastError ?: "Capture setup failed")

        frameLock.withLock {
            val initialCur = overflowLatest ?: if (latestSlotIndex >= 0) slots[latestSlotIndex] else null
            val hasInitialMatch = initialCur != null && initialCur.width == targetW && initialCur.height == targetH
            val effectiveWaitMs = if (wasCold || !hasInitialMatch) {
                maxOf(waitTimeoutMs, firstFrameTimeoutMs)
            } else {
                waitTimeoutMs
            }
            val deadlineNs = System.nanoTime() + effectiveWaitMs * 1_000_000L

            while (true) {
                if (!isGranted) {
                    return AcquireResult.NotGranted
                }
                if (!warmFlag) {
                    return AcquireResult.Error("Capture paused")
                }

                val cur = overflowLatest ?: if (latestSlotIndex >= 0) slots[latestSlotIndex] else null
                val matchesDims = cur != null && cur.width == targetW && cur.height == targetH

                if (matchesDims && cur != null) {
                    if (afterSeq == 0L || cur.seq > afterSeq) {
                        if (cur.index >= 0) cur.refCount++
                        return AcquireResult.Frame(FrameLease(cur))
                    }
                    if (effectiveWaitMs <= 0L) {
                        return AcquireResult.Unchanged(
                            cur.seq, cur.width, cur.height, cur.nativeWidth, cur.nativeHeight
                        )
                    }
                }

                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) {
                    return if (matchesDims && cur != null) {
                        AcquireResult.Unchanged(
                            cur.seq, cur.width, cur.height, cur.nativeWidth, cur.nativeHeight
                        )
                    } else {
                        lastError = "No frame captured within timeout"
                        AcquireResult.Error(lastError!!)
                    }
                }

                try {
                    frameReady.awaitNanos(remNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return AcquireResult.Error("Interrupted")
                }
            }
        }
    }

    /**
     * Backwards-compatible Bitmap capture for HTTP /screenshot (now backed by warm capture).
     */
    fun captureScreenshot(context: Context, width: Int? = null, height: Int? = null): Bitmap? {
        return when (val res = acquireFrame(context, width, height, afterSeq = 0L, waitTimeoutMs = 0L)) {
            is AcquireResult.Frame -> res.lease.use { lease ->
                val s = lease.slot
                val rowPadding = s.rowStride - s.pixelStride * s.width
                val bitmapWidth = s.width + rowPadding / s.pixelStride
                val rawBitmap = Bitmap.createBitmap(bitmapWidth, s.height, Bitmap.Config.ARGB_8888)
                rawBitmap.copyPixelsFromBuffer(ByteBuffer.wrap(s.data, 0, s.byteLength))
                if (rowPadding > 0) {
                    val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, s.width, s.height)
                    rawBitmap.recycle()
                    cropped
                } else {
                    rawBitmap
                }
            }
            is AcquireResult.NotGranted -> null
            is AcquireResult.Error -> null
            is AcquireResult.Unchanged -> null
        }
    }

    /**
     * Pause screen mirroring via `VirtualDisplay.setSurface(null)`, close [ImageReader], and
     * release cached frame memory. Keeps [VirtualDisplay] and [MediaProjection] alive so
     * future captures resume safely on Android 14+ without re-calling `createVirtualDisplay()`.
     */
    fun releaseVirtualDisplay() {
        synchronized(lifecycleLock) {
            pauseVirtualDisplayLocked()
        }
        frameLock.withLock {
            frameReady.signalAll()
        }
    }

    private fun pauseVirtualDisplayLocked() {
        captureHandler?.removeCallbacks(idleReleaseRunnable)
        displayGen.incrementAndGet()
        warmFlag = false
        try { virtualDisplay?.surface = null } catch (_: Exception) {}
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null

        frameLock.withLock {
            latestSlotIndex = -1
            overflowLatest = null
            for (s in slots) {
                if (s.refCount == 0) {
                    s.data = ByteArray(0)
                    s.byteLength = 0
                    s.seq = 0L
                }
            }
        }
    }

    private fun destroyVirtualDisplayLocked() {
        pauseVirtualDisplayLocked()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        vdWidth = 0
        vdHeight = 0
        vdDensityDpi = 0
    }

    fun releaseProjection() {
        synchronized(lifecycleLock) {
            destroyVirtualDisplayLocked()
            try { mediaProjection?.stop() } catch (_: Exception) {}
            mediaProjection = null
            pendingResultData = null
            pendingResultCode = 0
            isGranted = false
            try { captureThread?.quitSafely() } catch (_: Exception) {}
            captureThread = null
            captureHandler = null
        }
        frameLock.withLock {
            frameReady.signalAll()
        }
    }
}
