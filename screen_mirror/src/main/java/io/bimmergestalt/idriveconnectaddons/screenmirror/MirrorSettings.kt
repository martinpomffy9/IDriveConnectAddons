package io.bimmergestalt.idriveconnectaddons.screenmirror

import android.content.Context
import android.content.SharedPreferences

/**
 * Live-tunable settings for the mirroring pipeline.
 * Stored in SharedPreferences so they survive a reconnect,
 * and re-read on every frame so a slider takes effect immediately.
 */
object MirrorSettings {
    private const val PREFS = "mirror_settings"

    // Starting positions found best on an F31 with HU_ENTRYNAV (ID4, 800x480
    // panel) and a Galaxy S20 held in landscape: Google Maps fills the screen.
    // Only where the sliders start; everything stays adjustable.
    const val DEFAULT_CANVAS_WIDTH = 930
    const val DEFAULT_CANVAS_HEIGHT = 529
    const val DEFAULT_OFFSET_X = -226
    const val DEFAULT_OFFSET_Y = -66
    const val DEFAULT_CROP_LEFT = 84
    const val DEFAULT_CROP_RIGHT = 113
    const val DEFAULT_CROP_TOP = 57
    const val DEFAULT_CROP_BOTTOM = 63
    const val DEFAULT_QUALITY = 30
    const val DEFAULT_MOVING_QUALITY = 20
    const val DEFAULT_MAX_FPS = 25
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }
    }

    private fun getInt(key: String, default: Int): Int = prefs?.getInt(key, default) ?: default
    private fun putInt(key: String, value: Int) { prefs?.edit()?.putInt(key, value)?.apply() }
    private fun getBool(key: String, default: Boolean): Boolean = prefs?.getBoolean(key, default) ?: default
    private fun putBool(key: String, value: Boolean) { prefs?.edit()?.putBoolean(key, value)?.apply() }

    // --- Canvas: the virtual screen the phone mirrors into ---
    /** Width of the capture canvas, in car pixels */
    var canvasWidth: Int
        get() = getInt("canvasWidth", DEFAULT_CANVAS_WIDTH)
        set(value) = putInt("canvasWidth", value.coerceIn(160, 2048))
    /** Height of the capture canvas, in car pixels */
    var canvasHeight: Int
        get() = getInt("canvasHeight", DEFAULT_CANVAS_HEIGHT)
        set(value) = putInt("canvasHeight", value.coerceIn(120, 1200))

    // --- Position: where the image lands on the car screen ---
    /** Horizontal position of the image, negative moves it left */
    var offsetX: Int
        get() = getInt("offsetX", DEFAULT_OFFSET_X)
        set(value) = putInt("offsetX", value.coerceIn(-600, 600))
    /** Vertical position of the image, negative moves it up */
    var offsetY: Int
        get() = getInt("offsetY", DEFAULT_OFFSET_Y)
        set(value) = putInt("offsetY", value.coerceIn(-600, 600))

    // --- Crop: trim the captured canvas before sending ---
    // Each edge separately, in canvas pixels. Cropping never moves the rest of
    // the picture: the position is compensated, so trimmed edges simply vanish.
    /** Pixels removed from the left edge */
    var cropLeft: Int
        get() = getInt("cropLeftPx", DEFAULT_CROP_LEFT).coerceIn(0, 1000)
        set(value) = putInt("cropLeftPx", value.coerceIn(0, 1000))
    /** Pixels removed from the right edge */
    var cropRight: Int
        get() = getInt("cropRightPx", DEFAULT_CROP_RIGHT).coerceIn(0, 1000)
        set(value) = putInt("cropRightPx", value.coerceIn(0, 1000))
    /** Pixels removed from the top edge */
    var cropTop: Int
        get() = getInt("cropTopPx", DEFAULT_CROP_TOP).coerceIn(0, 600)
        set(value) = putInt("cropTopPx", value.coerceIn(0, 600))
    /** Pixels removed from the bottom edge */
    var cropBottom: Int
        get() = getInt("cropBottomPx", DEFAULT_CROP_BOTTOM).coerceIn(0, 600)
        set(value) = putInt("cropBottomPx", value.coerceIn(0, 600))

    /**
     * Detail level, 20..100 percent.
     * Below 100 the frame is shrunk and stretched back to full size before
     * compressing: the picture keeps its dimensions but loses fine detail,
     * which makes the JPEG considerably smaller.
     */
    var scale: Int
        get() = getInt("scale", 100).coerceIn(20, 100)
        set(value) = putInt("scale", value.coerceIn(20, 100))

    /** JPEG quality, 10..95 */
    var quality: Int
        get() = getInt("quality", DEFAULT_QUALITY).coerceIn(10, 95)
        set(value) = putInt("quality", value.coerceIn(10, 95))

    /**
     * Adaptive quality: while the picture keeps changing, frames go out at
     * [movingQuality], which is quicker to send; once it holds still, one frame
     * at the full [quality] replaces it. Off means every frame uses [quality].
     */
    var adaptiveQuality: Boolean
        get() = getBool("adaptiveQuality", false)
        set(value) = putBool("adaptiveQuality", value)

    /** JPEG quality for frames sent while the picture is moving, 10..95 */
    var movingQuality: Int
        get() = getInt("movingQuality", DEFAULT_MOVING_QUALITY).coerceIn(10, 95)
        set(value) = putInt("movingQuality", value.coerceIn(10, 95))

    /**
     * Auto FPS: find the fastest stable frame rate by watching how long the car
     * takes for each frame, instead of setting [maxFps] by hand. Off means
     * [maxFps] applies as before.
     */
    var autoFps: Boolean
        get() = getBool("autoFps", false)
        set(value) = putBool("autoFps", value)

    /** Frames per second cap, 0 means as fast as the car allows */
    var maxFps: Int
        get() = getInt("maxFps", DEFAULT_MAX_FPS).coerceIn(0, 25)
        set(value) = putInt("maxFps", value.coerceIn(0, 25))

    /**
     * How many frames may be on their way to the car at once.
     * One means the old behaviour, waiting for each frame to be acknowledged.
     */
    var inFlight: Int
        get() = getInt("inFlight", 3).coerceIn(1, 3)
        set(value) = putInt("inFlight", value.coerceIn(1, 3))

    /** Do not resend a frame identical to the previous one */
    var skipUnchanged: Boolean
        get() = getBool("skipUnchanged", true)
        set(value) = putBool("skipUnchanged", value)

    /** Compress from a 16 bit bitmap instead of 32 bit */
    var lowColorDepth: Boolean
        get() = getBool("lowColorDepth", false)
        set(value) = putBool("lowColorDepth", value)

    /** Milliseconds each frame should be held, derived from maxFps */
    val minFrameTime: Long
        get() = if (maxFps <= 0) 0L else 1000L / maxFps

    /** Forget every tuning value and return to the defaults above */
    fun resetTuning() {
        prefs?.edit()?.clear()?.apply()
    }

}
