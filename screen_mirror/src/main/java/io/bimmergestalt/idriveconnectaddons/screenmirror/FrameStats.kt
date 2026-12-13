package io.bimmergestalt.idriveconnectaddons.screenmirror

import androidx.lifecycle.MutableLiveData

/**
 * Rolling measurements of the mirroring pipeline,
 * so the bottleneck can be seen instead of guessed.
 */
object FrameStats {
    private const val WINDOW = 20

    /** Bumped with every build, so the running version is never in doubt */
    const val TUNING_VERSION = "v13"

    /** The frame rate Auto FPS is currently aiming for */
    @Volatile var autoFpsTarget = 0.0

    /** JPEG quality of the most recent frame, shows adaptive quality at work */
    @Volatile var lastQuality = 0

    /** Whether images go out without waiting for the car to answer */
    var asyncSending = false


    private val compressTimes = ArrayDeque<Long>()
    private val sendTimes = ArrayDeque<Long>()
    private val frameSizes = ArrayDeque<Long>()
    private val frameTimestamps = ArrayDeque<Long>()

    private var skipped = 0L
    private var sent = 0L

    /** Formatted single-line summary for the phone UI */
    val summary = MutableLiveData("")
    /** The capture geometry currently in use, for the phone UI */
    val geometry = MutableLiveData("")

    @Synchronized
    fun recordFrame(compressMs: Long, sendMs: Long, bytes: Int) {
        sent += 1
        val now = System.currentTimeMillis()
        push(compressTimes, compressMs)
        push(sendTimes, sendMs)
        push(frameSizes, bytes.toLong())
        push(frameTimestamps, now)
        publish()
    }

    @Synchronized
    fun recordSkip() {
        skipped += 1
    }

    @Synchronized
    fun reset() {
        compressTimes.clear()
        sendTimes.clear()
        frameSizes.clear()
        frameTimestamps.clear()
        skipped = 0
        sent = 0
        summary.postValue("")
    }

    fun reportGeometry(canvasWidth: Int, canvasHeight: Int, outputWidth: Int, outputHeight: Int, detail: Int) {
        val cropped = canvasWidth != outputWidth || canvasHeight != outputHeight
        val text = StringBuilder()
        val path = if (asyncSending) "async" else "sync"
        text.append("$TUNING_VERSION $path   canvas ${canvasWidth}x${canvasHeight}")
        if (cropped) {
            text.append("  ->  sent ${outputWidth}x${outputHeight}")
        }
        if (detail < 100) {
            text.append("  detail ${detail}%")
        }
        val pixels = outputWidth.toLong() * outputHeight.toLong()
        text.append("  (${pixels / 1000} kpx)")
        geometry.postValue(text.toString())
    }

    private fun <T> push(queue: ArrayDeque<T>, value: T) {
        queue.addLast(value)
        while (queue.size > WINDOW) {
            queue.removeFirst()
        }
    }


    private fun publish() {
        val fps = if (frameTimestamps.size >= 2) {
            val span = frameTimestamps.last() - frameTimestamps.first()
            if (span > 0) 1000.0 * (frameTimestamps.size - 1) / span else 0.0
        } else 0.0
        val avgCompress = compressTimes.average()
        val avgSend = sendTimes.average()
        val avgSize = frameSizes.average() / 1024.0
        val auto = if (MirrorSettings.autoFps) String.format("   auto %.1f", autoFpsTarget) else ""
        summary.postValue(
            String.format(
                "%.1f FPS   %.0f kB   q%d   compress %.0f ms   send %.0f ms   skipped %d",
                fps, avgSize, lastQuality, avgCompress, avgSend, skipped
            ) + auto
        )
    }
}
