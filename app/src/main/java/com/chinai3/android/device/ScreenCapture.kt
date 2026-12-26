package com.chinai3.android.device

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
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private const val TAG = "ScreenCapture"

/**
 * The agent's EYES — and the deliberate replacement for the desktop's AT-SPI
 * tree-first perception. Instead of walking an accessibility tree, we hand the
 * vision model a real screenshot and let it reason about pixels. That works on
 * apps that ship no accessibility metadata at all (canvas games, video players,
 * custom-rendered UIs) — precisely where a tree-first agent is blind.
 *
 * Capture strategy: ONE permanent ImageReader listener maintains a latest-frame
 * cache, and [grabBlocking] reads from that cache.
 *
 * The earlier design attached a fresh listener per grab and "nudged" the
 * producer with acquireLatestImage(). That call CONSUMES the newest frame, so on
 * a static screen — where MediaProjection produces no further frames — the grab
 * listener never fired and the capture timed out. The agent then reported it as
 * "no screen-recording permission", which was both wrong and intermittent.
 * A static screen simply means the cached frame is still the correct one.
 */
class ScreenCapture(private val ctx: Context) {

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var thread: HandlerThread? = null

    // ---- latest frame cache, written by the reader thread, read by callers ----
    private val frameLock = Any()
    private var latestArgb: IntArray? = null
    private var latestW = 0
    private var latestH = 0
    private var frameSeq = 0L
    private var acceptedFrames = 0L

    @Volatile
    var lastError: String? = null
        private set

    val isProjecting: Boolean get() = projection != null

    /** Intent the user must approve once, per projection session. */
    fun consentIntent(): Intent =
        (ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)
            .createScreenCaptureIntent()

    fun start(resultCode: Int, data: Intent?) {
        stop()
        if (data == null) {
            lastError = ERROR_NO_CONSENT
            return
        }
        val mgr = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = try {
            mgr.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            lastError = "getMediaProjection failed: ${t.message}"
            Log.e(TAG, "getMediaProjection failed", t)
            null
        } ?: return

        projection = p
        lastError = null

        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped by system/user")
                stop()
            }
        }, mainHandler)

        thread = HandlerThread("screen-capture").also { it.start() }
        Log.i(TAG, "media projection started")
    }

    fun stop() {
        try { display?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        display = null; reader = null; projection = null
        thread?.quitSafely(); thread = null
        synchronized(frameLock) {
            latestArgb = null; latestW = 0; latestH = 0; frameSeq = 0; acceptedFrames = 0
        }
    }

    // ------------------------------------------------------------- the display

    /** True when the projection exists and a usable display is attached. */
    private fun ensureDisplay(): Boolean {
        val proj = projection
        if (proj == null) {
            lastError = ERROR_NOT_PROJECTING
            return false
        }
        if (display != null && reader != null) return true

        val (w, h, dpi) = realMetrics()
        val rw = w.coerceAtLeast(1)
        val rh = h.coerceAtLeast(1)

        // A previous failed attempt may have left a reader behind.
        try { reader?.close() } catch (_: Throwable) {}
        reader = null

        val t = thread ?: HandlerThread("screen-capture").also { it.start(); thread = it }
        val frameHandler = Handler(t.looper)

        val r = ImageReader.newInstance(rw, rh, PixelFormat.RGBA_8888, 2)
        // ONE listener for the whole session. It never changes, so no grab can
        // race another, and no frame is consumed by anyone but the cache.
        r.setOnImageAvailableListener({ source -> onFrame(source) }, frameHandler)
        reader = r

        display = try {
            proj.createVirtualDisplay(
                "chinai3", rw, rh, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface, null, frameHandler,
            )
        } catch (t2: Throwable) {
            lastError = "VIRTUAL_DISPLAY_FAILED: ${t2.message}"
            Log.e(TAG, "createVirtualDisplay failed", t2)
            null
        }

        if (display == null) {
            // Leave nothing half-built so the next attempt starts clean.
            try { r.close() } catch (_: Throwable) {}
            reader = null
            if (lastError == null) lastError = "VIRTUAL_DISPLAY_FAILED"
            return false
        }
        lastError = null
        return true
    }

    private fun onFrame(source: ImageReader) {
        val img = try {
            source.acquireLatestImage()
        } catch (t: Throwable) {
            Log.w(TAG, "acquireLatestImage failed", t)
            null
        } ?: return
        try {
            val w = img.width
            val h = img.height
            if (w <= 0 || h <= 0) return
            val plane = img.planes[0]
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val buffer = plane.buffer
            // rewind so the row maths is relative to the START of this frame.
            buffer.rewind()
            val raw = ByteArray(rowStride * h)
            val read = minOf(raw.size, buffer.remaining())
            buffer.get(raw, 0, read)

            val argb = ScreenPixels.toArgb(raw, w, h, rowStride, pixelStride)
            synchronized(frameLock) {
                latestArgb = argb
                latestW = w
                latestH = h
                frameSeq++
                if (!ScreenPixels.isUniform(argb)) acceptedFrames++
            }
        } catch (t: Throwable) {
            Log.w(TAG, "frame conversion failed", t)
        } finally {
            try { img.close() } catch (_: Throwable) {}
        }
    }

    // ------------------------------------------------------------------- grab

    /**
     * Grabs one frame. Blocking by design — callers run it on Dispatchers.IO.
     * Returns null and sets [lastError] only when there is genuinely nothing to
     * return.
     *
     * @param wantFreshMs how long to wait for a frame NEWER than the cached one.
     *   Pass 0 to take the cache as-is.
     */
    fun grabBlocking(wantFreshMs: Long = 0L, timeoutMs: Long = 4000L): Bitmap? {
        if (!ensureDisplay()) return null

        // 1. Wait briefly for a new frame, so successive looks can see a change.
        if (wantFreshMs > 0) {
            val startSeq = synchronized(frameLock) { frameSeq }
            val deadline = System.currentTimeMillis() + wantFreshMs
            while (System.currentTimeMillis() < deadline) {
                if (synchronized(frameLock) { frameSeq } > startSeq) break
                try { Thread.sleep(16) } catch (_: InterruptedException) { break }
            }
        }

        // 2. Yield whatever the cache holds.
        synchronized(frameLock) {
            val argb = latestArgb
            if (argb != null && latestW > 0 && latestH > 0) {
                lastError = null
                return Bitmap.createBitmap(argb, latestW, latestH, Bitmap.Config.ARGB_8888)
            }
        }

        // 3. Nothing cached yet (just started). Wait for the first frame.
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            synchronized(frameLock) {
                val argb = latestArgb
                if (argb != null && latestW > 0 && latestH > 0) {
                    lastError = null
                    return Bitmap.createBitmap(argb, latestW, latestH, Bitmap.Config.ARGB_8888)
                }
            }
            try { Thread.sleep(16) } catch (_: InterruptedException) { break }
        }

        lastError = ERROR_NO_FRAME
        return null
    }

    /**
     * Waits for a genuinely new frame, for callers that just performed an action
     * and need to see its effect rather than the previous screen.
     */
    fun grabFreshBlocking(waitMs: Long = 900L): Bitmap? =
        grabBlocking(wantFreshMs = waitMs, timeoutMs = 4000L)

    suspend fun grab(): Bitmap? = withContext(Dispatchers.IO) { grabBlocking() }

    private fun realMetrics(): Triple<Int, Int, Int> {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = ctx.resources.displayMetrics.densityDpi
        // getCurrentWindowMetrics needs a context tied to a display; from an
        // Application context it can throw, and a mediaProjection service holds
        // exactly that kind of context. Fall back rather than fail the capture.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val b = wm.currentWindowMetrics.bounds
                if (b.width() > 0 && b.height() > 0) {
                    return Triple(b.width(), b.height(), dpi)
                }
            }
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
    }

    /**
     * Encodes a screenshot for the vision model — FULL RESOLUTION, no downscale.
     *
     * It used to shrink to 1280px at JPEG q72, which is exactly the wrong
     * trade-off here: the reason to send pixels instead of relying on OCR is the
     * small text (settings labels, timestamps, button glyphs), and that is the
     * first thing resampling destroys. The user asked for no compression, so the
     * bitmap goes out as-is at quality [quality].
     *
     * This does make the request bigger; see MAX_IMAGES_PER_TURN for the cap that
     * keeps it bounded.
     */
    fun toVisionJpeg(bmp: Bitmap, quality: Int = 95): ByteArray {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        return bos.toByteArray()
    }

    /** 视觉模型用：PNG 无损、全分辨率，不做 JPEG 有损压缩。 */
    fun toVisionPng(bmp: Bitmap): ByteArray {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        return bos.toByteArray()
    }

    fun toBase64(jpeg: ByteArray): String = Base64.encodeToString(jpeg, Base64.NO_WRAP)

    /** PNG for the WebView's <img> preview; small enough for an HTTP response. */
    fun toWebPng(bmp: Bitmap, maxEdge: Int = 900): ByteArray {
        val scale = minOf(1.0, maxEdge.toDouble() / maxOf(bmp.width, bmp.height))
        val scaled = if (scale < 1.0)
            Bitmap.createScaledBitmap(
                bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1), true,
            )
        else bmp
        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 90, bos)
        if (scaled !== bmp) scaled.recycle()
        return bos.toByteArray()
    }

    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())

        const val ERROR_NO_CONSENT = "NO_CONSENT_DATA"
        const val ERROR_NOT_PROJECTING = "NOT_PROJECTING"
        const val ERROR_NO_FRAME = "NO_FRAME_YET"

        /** True when the failure is really "the user has not granted capture". */
        fun isPermissionProblem(err: String?): Boolean =
            err == ERROR_NO_CONSENT || err == ERROR_NOT_PROJECTING
    }
}
