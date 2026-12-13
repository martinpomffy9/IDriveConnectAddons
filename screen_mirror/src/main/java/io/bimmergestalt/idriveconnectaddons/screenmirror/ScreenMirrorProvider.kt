package io.bimmergestalt.idriveconnectaddons.screenmirror

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.PorterDuff
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import androidx.lifecycle.MutableLiveData
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

enum class MirroringState {
    NOT_ALLOWED,
    WAITING,
    ACTIVE
}

/** The size and placement of the picture that is sent to the car */
data class MirrorGeometry(
    val canvasWidth: Int, val canvasHeight: Int,
    val cropLeft: Int, val cropTop: Int,
    val outputWidth: Int, val outputHeight: Int,
    val positionX: Int, val positionY: Int
)

/** Everything that decides how a captured picture is compressed */
private data class EncodeKey(
    val geometry: MirrorGeometry,
    val quality: Int,
    val detail: Int,
    val lowColorDepth: Boolean
)

/**
 * Captures the phone screen and feeds JPEG frames to the car.
 *
 * Capture and compression run on their own thread; only the Etch call that
 * hands the bytes to the car runs on the car thread, so the next frame is
 * already being prepared while the current one is in flight.
 */
class ScreenMirrorProvider(val carHandler: Handler) {
    companion object {
        /** Projection is provided by the RequestActivity after fetching permission */
        var projection: MediaProjection? = null
            set(value) {
                field = value
                state.postValue(if (field == null) MirroringState.NOT_ALLOWED else MirroringState.WAITING)
            }

        /** The current state to display in the phone UI */
        var state = MutableLiveData(MirroringState.NOT_ALLOWED)

        /** How long to wait before checking on a pipeline that went quiet */
        const val WATCHDOG_DELAY = 200L

        /** How long the picture must hold still before the sharp frame is sent */
        const val SETTLE_TIME = 300L

        /** Auto FPS starts at 10 FPS and stays between 2 and 25 */
        const val AUTO_START_FPS = 10.0
        const val AUTO_MIN_FPS = 2.0
        const val AUTO_MAX_FPS = 25.0
        /** How long Auto FPS measures before each adjustment */
        const val AUTO_WINDOW = 2000L
        /** Frames that had to wait before a window counts as wanting more */
        const val AUTO_MIN_DEMAND = 3
    }

    /** The geometry the car reported, used until the sliders say otherwise */
    private var carSize = Point(800, 480)

    // Display priority, as Android uses for drawing the UI, so capture and
    // compression are not queued behind ordinary background work.
    private val worker = HandlerThread("ScreenMirrorCapture", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val workerHandler = Handler(worker.looper)

    private var imageReader: ImageReader? = null
    private var display: VirtualDisplay? = null

    /** Reused objects, to keep the garbage collector out of the frame loop */
    private var captureBmp: Bitmap? = null
    /** Whether captureBmp holds a frame that has not been sent yet */
    private var haveCapture = false
    private var outputBmp: Bitmap? = null
    private var outputCanvas: Canvas? = null
    private var smallBmp: Bitmap? = null
    private var smallCanvas: Canvas? = null
    private val scaleFilter = Paint().apply { isFilterBitmap = true }
    private val jpg = ByteArrayOutputStream()
    private val crc = CRC32()

    private var lastFrameTime = 0L
    // auto FPS state
    private var autoFpsTarget = AUTO_START_FPS
    private var windowStart = 0L
    private var windowDelivered = 0
    /** Frames ready to go that had to wait, for the cap or for the car */
    private var windowDemand = 0

    // adaptive quality state
    private var haveContentHash = false
    private var lastContentHash = 0
    private var lastChangeTime = 0L
    private var sharpSentSinceChange = true
    private var hashBuffer: IntArray? = null

    /** When the capture loop is next due to wake, so a later wakeup cannot delay it */
    private var nextPollAt = Long.MAX_VALUE
    private var lastChecksum = 0L
    private var activeGeometry: MirrorGeometry? = null
    private var inFlightCount = 0
    /** Whether a new picture arrived since the last frame was compressed */
    private var captureChangedSinceEncode = false
    /** Everything that decided how the last frame was compressed */
    private var lastEncodeKey: EncodeKey? = null

    /**
     * Set while the car app is visible, ready to display images.
     * The second argument must be called once the car has taken the frame.
     */
    var callback: ((ByteArray, () -> Unit) -> Unit)? = null

    /** Called on the car thread when the picture's size or position changes */
    var geometryCallback: ((MirrorGeometry) -> Unit)? = null

    /** The geometry the car reported, as a starting point for the sliders */
    fun setSize(width: Int, height: Int) {
        carSize.set(width, height)
    }

    fun currentGeometry(): MirrorGeometry {
        val canvasWidth = (if (MirrorSettings.canvasWidth > 0) MirrorSettings.canvasWidth else carSize.x)
            .coerceIn(160, 2048)
        val canvasHeight = (if (MirrorSettings.canvasHeight > 0) MirrorSettings.canvasHeight else carSize.y)
            .coerceIn(120, 1200)
        // never crop so much that less than 16 pixels remain
        val cropLeft = MirrorSettings.cropLeft.coerceIn(0, canvasWidth - 16)
        val cropRight = MirrorSettings.cropRight.coerceIn(0, canvasWidth - 16 - cropLeft)
        val cropTop = MirrorSettings.cropTop.coerceIn(0, canvasHeight - 16)
        val cropBottom = MirrorSettings.cropBottom.coerceIn(0, canvasHeight - 16 - cropTop)
        val outputWidth = canvasWidth - cropLeft - cropRight
        val outputHeight = canvasHeight - cropTop - cropBottom
        return MirrorGeometry(
            canvasWidth, canvasHeight,
            cropLeft, cropTop,
            outputWidth, outputHeight,
            // Shift by the cropped amount, so every remaining pixel lands exactly
            // where it was before cropping. Without this the whole picture jumped
            // up and left, and the crop looked lopsided.
            MirrorSettings.offsetX + cropLeft, MirrorSettings.offsetY + cropTop
        )
    }

    fun start() {
        workerHandler.post {
            prepareCapture()
            schedulePoll(0)
        }
    }

    fun pause() {
        workerHandler.post {
            display?.surface = null
            workerHandler.removeCallbacks(poll)
            nextPollAt = Long.MAX_VALUE
            inFlightCount = 0
            lastEncodeKey = null
            state.postValue(if (projection == null) MirroringState.NOT_ALLOWED else MirroringState.WAITING)
        }
    }

    fun stop() {
        workerHandler.post {
            display?.surface = null
            workerHandler.removeCallbacks(poll)
            nextPollAt = Long.MAX_VALUE
            inFlightCount = 0
            lastEncodeKey = null
            imageReader?.close()
            imageReader = null
            display?.release()
            display = null
            projection?.stop()
            projection = null
            releaseBitmaps()
        }
        worker.quitSafely()
    }

    private val poll = Runnable {
        nextPollAt = Long.MAX_VALUE
        prepareCapture()
        fetchImage()
        schedulePoll(WATCHDOG_DELAY)
    }

    /**
     * Wakes the capture loop after the given delay.
     *
     * A later wakeup never replaces one that is already due sooner: the frame
     * rate cap asks for a precise moment, and the watchdog that follows it in
     * the loop would otherwise push that moment out to its own, longer delay.
     */
    private fun schedulePoll(time: Long = WATCHDOG_DELAY) {
        if (callback == null) return
        val now = System.currentTimeMillis()
        val due = now + time
        if (nextPollAt in (now + 1)..due) {
            return      // an earlier wakeup is already on its way
        }
        workerHandler.removeCallbacks(poll)
        nextPollAt = due
        workerHandler.postDelayed(poll, time)
    }

    private val imageListener = ImageReader.OnImageAvailableListener {
        fetchImage()
    }

    /**
     * Creates the capture pipeline, or rebuilds it when the canvas size changed.
     * Also runs while waiting for the user to grant permission.
     */
    @SuppressLint("WrongConstant")
    private fun prepareCapture() {
        val projection = projection ?: return
        val geometry = currentGeometry()
        val existing = imageReader

        if (existing != null &&
            existing.width == geometry.canvasWidth &&
            existing.height == geometry.canvasHeight) {
            // resuming after a pause
            if (display?.surface == null) {
                display?.surface = existing.surface
                state.postValue(MirroringState.ACTIVE)
            }
            publishGeometry(geometry)
            return
        }

        // the canvas changed, or this is the first run
        display?.surface = null
        display?.release()
        display = null
        existing?.close()
        imageReader = null
        releaseBitmaps()

        val reader = ImageReader.newInstance(
            geometry.canvasWidth, geometry.canvasHeight, PixelFormat.RGBA_8888, 2
        )
        reader.setOnImageAvailableListener(imageListener, workerHandler)
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        val created = try {
            projection.createVirtualDisplay(
                "idrive-screen-mirror", reader.width, reader.height, 200,
                flags, reader.surface, null, workerHandler
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to create mirror display", e)
            null
        }
        if (created != null) {
            imageReader = reader
            display = created
            state.postValue(MirroringState.ACTIVE)
            publishGeometry(geometry)
        } else {
            reader.close()
            Companion.projection = null     // didn't work, request a new Projection
        }
    }

    /** Tells the car app to move or resize the image component */
    private fun publishGeometry(geometry: MirrorGeometry) {
        if (activeGeometry == geometry) return
        activeGeometry = geometry
        lastChecksum = 0
        FrameStats.reportGeometry(
            geometry.canvasWidth, geometry.canvasHeight,
            geometry.outputWidth, geometry.outputHeight,
            MirrorSettings.scale
        )
        val applier = geometryCallback ?: return
        carHandler.post { applier(geometry) }
    }

    private fun fetchImage() {
        if (callback == null) return
        // Every slot to the car is taken. Keep the newest picture, but compress
        // nothing yet: it is compressed the moment a slot frees, so the car always
        // gets the freshest frame instead of one that waited, already compressed,
        // for its turn. The queue is still drained, or the display stops producing.
        if (inFlightCount >= MirrorSettings.inFlight) {
            if (keepLatestImage()) windowDemand += 1
            return
        }

        val minFrameTime = currentMinFrameTime()
        if (minFrameTime > 0) {
            val frameDelay = minFrameTime - (System.currentTimeMillis() - lastFrameTime)
            if (frameDelay > 0) {
                // Take the waiting frame out of the queue, but hold on to its
                // pixels. The reader only holds two images and a full queue stops
                // the virtual display, yet simply dropping it meant the deadline
                // arrived to an empty queue and then waited for the next redraw.
                if (keepLatestImage()) windowDemand += 1
                schedulePoll(frameDelay)
                return
            }
        }

        val geometry = currentGeometry()
        if (geometry.canvasWidth != imageReader?.width || geometry.canvasHeight != imageReader?.height) {
            prepareCapture()
            return
        }
        publishGeometry(geometry)

        keepLatestImage()
        if (!haveCapture) return        // nothing has been drawn yet

        val quality = chooseQuality(geometry) ?: return

        // Nothing new was captured since the last frame, and nothing about how it
        // would be encoded has changed, so compressing it again would produce the
        // same bytes. Skip before compressing: on a still picture this used to
        // compress the same frame five times a second only to throw it away.
        val encodeKey = EncodeKey(geometry, quality, MirrorSettings.scale, MirrorSettings.lowColorDepth)
        if (!captureChangedSinceEncode && encodeKey == lastEncodeKey) {
            FrameStats.recordSkip()
            return
        }

        lastFrameTime = System.currentTimeMillis()
        val compressStart = System.nanoTime()
        val jpegData = try {
            encodeFrame(geometry, quality)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prepare frame", e)
            null
        }
        captureChangedSinceEncode = false
        lastEncodeKey = encodeKey
        if (jpegData == null) return
        val compressMs = (System.nanoTime() - compressStart) / 1000000

        if (MirrorSettings.skipUnchanged) {
            crc.reset()
            crc.update(jpegData)
            val checksum = crc.value
            if (checksum == lastChecksum) {
                FrameStats.recordSkip()
                return
            }
            lastChecksum = checksum
        }

        FrameStats.lastQuality = quality
        inFlightCount += 1
        dispatchSend(jpegData, compressMs)
    }

    /** Hands a prepared frame to the car thread. Only ever one at a time. */
    private fun dispatchSend(frame: ByteArray, compressMs: Long) {
        carHandler.post {
            val sendStart = System.nanoTime()
            val finish = {
                val sendMs = (System.nanoTime() - sendStart) / 1000000
                FrameStats.recordFrame(compressMs, sendMs, frame.size)
                workerHandler.post { onSendComplete(sendMs) }
            }
            try {
                val send = callback
                if (send == null) {
                    finish()
                } else {
                    send(frame, finish)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send frame", e)
                finish()
            }
        }
    }

    /** The car took a frame: a slot is free, so compress and send the newest picture now */
    private fun onSendComplete(@Suppress("UNUSED_PARAMETER") sendMs: Long) {
        adaptPace()
        inFlightCount = (inFlightCount - 1).coerceAtLeast(0)
        schedulePoll(0)
    }

    /** Determine the proper Bitmap Config to match the screen format */
    private fun getBitmapConfig(imageFormat: Int): Bitmap.Config {
        return when (imageFormat) {
            ImageFormat.RGB_565 -> Bitmap.Config.RGB_565
            else -> Bitmap.Config.ARGB_8888
        }
    }

    /**
     * Copies the captured frame, applies the crop and the detail setting,
     * and compresses the result to JPEG.
     */
    /**
     * Copies the newest available capture, if there is one, and keeps it.
     * A frame held back by the frame rate cap is still worth keeping: when the
     * cap finally lets one through, the car gets this one rather than waiting
     * for the phone to redraw something.
     */
    private fun keepLatestImage(): Boolean {
        val image = imageReader?.acquireLatestImage() ?: return false
        try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val padding = planes[0].rowStride - planes[0].pixelStride * image.width
            val paddedWidth = image.width + padding / planes[0].pixelStride

            val existingCapture = captureBmp
            val capture: Bitmap = if (existingCapture != null &&
                existingCapture.width == paddedWidth && existingCapture.height == image.height) {
                existingCapture
            } else {
                Bitmap.createBitmap(paddedWidth, image.height, getBitmapConfig(image.format)).also {
                    captureBmp = it
                }
            }
            capture.copyPixelsFromBuffer(buffer)
            haveCapture = true
            captureChangedSinceEncode = true
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to copy the captured frame", e)
            return false
        } finally {
            image.close()
        }
    }

    /** Milliseconds each frame should be held, from Auto FPS or the Max FPS slider */
    private fun currentMinFrameTime(): Long {
        return if (MirrorSettings.autoFps) (1000.0 / autoFpsTarget).toLong() else MirrorSettings.minFrameTime
    }

    /**
     * Auto FPS: steers the frame rate by how many frames the car actually took.
     *
     * An earlier version watched the send time, which rises by design once
     * several frames are in flight, so it kept braking down to 2 FPS. This one
     * counts delivered frames over a two second window instead. When there was
     * more to send than went out and the car kept up, it allows one more FPS.
     * When the car fell behind, the cap drops to what was really delivered and
     * never below it, so it cannot collapse. A still picture sends nothing and
     * changes nothing.
     */
    private fun adaptPace() {
        if (!MirrorSettings.autoFps) {
            autoFpsTarget = AUTO_START_FPS
            windowStart = 0L
            windowDelivered = 0
            windowDemand = 0
            return
        }
        val now = System.currentTimeMillis()
        if (windowStart == 0L) {
            windowStart = now
            windowDelivered = 0
            windowDemand = 0
        }
        windowDelivered += 1
        val elapsed = now - windowStart
        if (elapsed < AUTO_WINDOW) return

        val delivered = windowDelivered * 1000.0 / elapsed
        if (windowDemand >= AUTO_MIN_DEMAND) {
            autoFpsTarget = if (delivered >= autoFpsTarget * 0.9) {
                (autoFpsTarget + 1.0).coerceAtMost(AUTO_MAX_FPS)        // keeping up: try more
            } else {
                delivered.coerceIn(AUTO_MIN_FPS, AUTO_MAX_FPS)          // falling behind: settle here
            }
        }
        FrameStats.autoFpsTarget = autoFpsTarget
        windowStart = now
        windowDelivered = 0
        windowDemand = 0
    }

    /**
     * Picks the JPEG quality for the next frame, or returns null when there is
     * nothing worth sending.
     *
     * With adaptive quality off this is always the normal quality, exactly as
     * before. With it on, a changing picture goes out at the lower moving
     * quality, and once the picture has held still for [SETTLE_TIME] a single
     * frame at full quality replaces the last blurry one.
     */
    private fun chooseQuality(geometry: MirrorGeometry): Int? {
        if (!MirrorSettings.adaptiveQuality) {
            sharpSentSinceChange = true     // forget any adaptive state
            haveContentHash = false
            return MirrorSettings.quality
        }
        val hash = contentHash(geometry)
        val now = System.currentTimeMillis()
        if (!haveContentHash || hash != lastContentHash) {
            haveContentHash = true
            lastContentHash = hash
            lastChangeTime = now
            sharpSentSinceChange = false
            return MirrorSettings.movingQuality
        }
        if (!sharpSentSinceChange) {
            val waited = now - lastChangeTime
            if (waited >= SETTLE_TIME) {
                sharpSentSinceChange = true
                return MirrorSettings.quality
            }
            // still settling: come back right when the sharp frame is due
            schedulePoll(SETTLE_TIME - waited)
        }
        return null     // unchanged, and the sharp version is already on screen
    }

    /**
     * Fingerprint of everything the car will show, every pixel of the cropped
     * area. Sampling only some pixels would be quicker, but it could miss a
     * small change such as a distance going from 190 m to 180 m, and leave the
     * old number on the screen.
     */
    private fun contentHash(geometry: MirrorGeometry): Int {
        val capture = captureBmp ?: return 0
        val width = geometry.outputWidth.coerceAtMost(capture.width - geometry.cropLeft)
        val height = geometry.outputHeight.coerceAtMost(capture.height - geometry.cropTop)
        if (width <= 0 || height <= 0) return 0
        val size = width * height
        val buffer = hashBuffer?.takeIf { it.size == size } ?: IntArray(size).also { hashBuffer = it }
        capture.getPixels(buffer, 0, width, geometry.cropLeft, geometry.cropTop, width, height)
        return java.util.Arrays.hashCode(buffer)
    }

    /** Crops, scales and compresses whatever was captured last */
    private fun encodeFrame(geometry: MirrorGeometry, quality: Int): ByteArray? {
        val capture = captureBmp ?: return null

        val outputConfig = if (MirrorSettings.lowColorDepth) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        val existingOutput = outputBmp
        val output: Bitmap
        if (existingOutput != null && existingOutput.width == geometry.outputWidth &&
            existingOutput.height == geometry.outputHeight && existingOutput.config == outputConfig) {
            output = existingOutput
        } else {
            output = Bitmap.createBitmap(geometry.outputWidth, geometry.outputHeight, outputConfig)
            outputBmp = output
            outputCanvas = Canvas(output)
        }
        val canvas: Canvas = outputCanvas ?: Canvas(output).also { outputCanvas = it }

        // the region of the capture that the car will actually show
        val source = Rect(
            geometry.cropLeft, geometry.cropTop,
            geometry.cropLeft + geometry.outputWidth,
            geometry.cropTop + geometry.outputHeight
        )
        val destination = Rect(0, 0, geometry.outputWidth, geometry.outputHeight)

        // The bitmaps are reused between frames, and the letterbox bands Android
        // adds around a rotated screen are transparent, not black. Drawn onto a
        // reused bitmap they let the previous frame show through, and the JPEG
        // bakes those leftovers in. Start every frame from solid black.
        canvas.drawColor(Color.BLACK, PorterDuff.Mode.SRC)

        val detail = MirrorSettings.scale
        if (detail < 100) {
            // shrink, then stretch back: same dimensions, less detail, smaller JPEG
            val smallWidth = (geometry.outputWidth * detail / 100).coerceAtLeast(16)
            val smallHeight = (geometry.outputHeight * detail / 100).coerceAtLeast(16)
            val existingSmall = smallBmp
            val small: Bitmap
            if (existingSmall != null && existingSmall.width == smallWidth &&
                existingSmall.height == smallHeight && existingSmall.config == outputConfig) {
                small = existingSmall
            } else {
                small = Bitmap.createBitmap(smallWidth, smallHeight, outputConfig)
                smallBmp = small
                smallCanvas = Canvas(small)
            }
            val shrinkCanvas: Canvas = smallCanvas ?: Canvas(small).also { smallCanvas = it }
            shrinkCanvas.drawColor(Color.BLACK, PorterDuff.Mode.SRC)
            shrinkCanvas.drawBitmap(capture, source, Rect(0, 0, smallWidth, smallHeight), scaleFilter)
            canvas.drawBitmap(small, null, destination, scaleFilter)
        } else {
            canvas.drawBitmap(capture, source, destination, scaleFilter)
        }

        jpg.reset()
        output.compress(Bitmap.CompressFormat.JPEG, quality, jpg)
        return jpg.toByteArray()
    }

    private fun releaseBitmaps() {
        captureBmp = null
        haveCapture = false
        hashBuffer = null
        haveContentHash = false
        outputBmp = null
        outputCanvas = null
        smallBmp = null
        smallCanvas = null
    }
}
