package io.bimmergestalt.idriveconnectaddons.screenmirror

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.lifecycle.MutableLiveData
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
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
    }

    /** The geometry the car reported, used until the sliders say otherwise */
    private var carSize = Point(800, 480)

    private val worker = HandlerThread("ScreenMirrorCapture").apply { start() }
    private val workerHandler = Handler(worker.looper)

    private var imageReader: ImageReader? = null
    private var display: VirtualDisplay? = null

    /** Reused objects, to keep the garbage collector out of the frame loop */
    private var captureBmp: Bitmap? = null
    private var outputBmp: Bitmap? = null
    private var outputCanvas: Canvas? = null
    private var smallBmp: Bitmap? = null
    private var smallCanvas: Canvas? = null
    private val scaleFilter = Paint().apply { isFilterBitmap = true }
    private val jpg = ByteArrayOutputStream()
    private val crc = CRC32()

    private var lastFrameTime = 0L
    private var lastChecksum = 0L
    private var activeGeometry: MirrorGeometry? = null
    private val inFlight = AtomicBoolean(false)

    /** Set while the car app is visible, ready to display images */
    var callback: ((ByteArray) -> Unit)? = null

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
        val cropLeft = canvasWidth * MirrorSettings.cropHorizontal / 100
        val cropTop = canvasHeight * MirrorSettings.cropVertical / 100
        val outputWidth = (canvasWidth - 2 * cropLeft).coerceAtLeast(16)
        val outputHeight = (canvasHeight - 2 * cropTop).coerceAtLeast(16)
        return MirrorGeometry(
            canvasWidth, canvasHeight,
            cropLeft, cropTop,
            outputWidth, outputHeight,
            MirrorSettings.offsetX, MirrorSettings.offsetY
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
            state.postValue(if (projection == null) MirroringState.NOT_ALLOWED else MirroringState.WAITING)
        }
    }

    fun stop() {
        workerHandler.post {
            display?.surface = null
            workerHandler.removeCallbacks(poll)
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
        prepareCapture()
        fetchImage()
        schedulePoll()
    }

    private fun schedulePoll(time: Long = 1000L) {
        if (callback != null) {
            workerHandler.removeCallbacks(poll)
            workerHandler.postDelayed(poll, time)
        }
    }

    private val imageListener = ImageReader.OnImageAvailableListener {
        fetchImage()
        schedulePoll()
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
        if (inFlight.get()) return      // the car is still chewing on the previous frame

        val minFrameTime = MirrorSettings.minFrameTime
        if (minFrameTime > 0) {
            val frameDelay = minFrameTime - (System.currentTimeMillis() - lastFrameTime)
            if (frameDelay > 0) {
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

        val image = imageReader?.acquireLatestImage() ?: return
        lastFrameTime = System.currentTimeMillis()
        val compressStart = System.nanoTime()
        val jpegData = try {
            buildFrame(image, geometry)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to prepare frame", e)
            null
        } finally {
            image.close()
        }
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

        inFlight.set(true)
        carHandler.post {
            val sendStart = System.nanoTime()
            try {
                callback?.invoke(jpegData)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send frame", e)
            }
            FrameStats.recordFrame(compressMs, (System.nanoTime() - sendStart) / 1000000, jpegData.size)
            inFlight.set(false)
            workerHandler.post { schedulePoll(0) }
        }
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
    private fun buildFrame(image: Image, geometry: MirrorGeometry): ByteArray {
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
            shrinkCanvas.drawBitmap(capture, source, Rect(0, 0, smallWidth, smallHeight), scaleFilter)
            canvas.drawBitmap(small, null, destination, scaleFilter)
        } else {
            canvas.drawBitmap(capture, source, destination, scaleFilter)
        }

        jpg.reset()
        output.compress(Bitmap.CompressFormat.JPEG, MirrorSettings.quality, jpg)
        return jpg.toByteArray()
    }

    private fun releaseBitmaps() {
        captureBmp = null
        outputBmp = null
        outputCanvas = null
        smallBmp = null
        smallCanvas = null
    }
}
