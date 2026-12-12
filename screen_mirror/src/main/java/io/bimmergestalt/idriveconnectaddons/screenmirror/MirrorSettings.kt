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

    /** True once the car's own dimensions have been stored as the starting point */
    var configured: Boolean
        get() = getBool("configured", false)
        set(value) = putBool("configured", value)

    // --- Canvas: the virtual screen the phone mirrors into ---
    /** Width of the capture canvas, in car pixels */
    var canvasWidth: Int
        get() = getInt("canvasWidth", 0)
        set(value) = putInt("canvasWidth", value.coerceIn(160, 2048))
    /** Height of the capture canvas, in car pixels */
    var canvasHeight: Int
        get() = getInt("canvasHeight", 0)
        set(value) = putInt("canvasHeight", value.coerceIn(120, 1200))

    // --- Position: where the image lands on the car screen ---
    /** Horizontal position of the image, negative moves it left */
    var offsetX: Int
        get() = getInt("offsetX", 0)
        set(value) = putInt("offsetX", value.coerceIn(-600, 600))
    /** Vertical position of the image, negative moves it up */
    var offsetY: Int
        get() = getInt("offsetY", 0)
        set(value) = putInt("offsetY", value.coerceIn(-600, 600))

    // --- Crop: trim the captured canvas before sending ---
    /** Percent trimmed from the left AND right edge, 0..40 */
    var cropHorizontal: Int
        get() = getInt("cropHorizontal", 0).coerceIn(0, 40)
        set(value) = putInt("cropHorizontal", value.coerceIn(0, 40))
    /** Percent trimmed from the top AND bottom edge, 0..40 */
    var cropVertical: Int
        get() = getInt("cropVertical", 0).coerceIn(0, 40)
        set(value) = putInt("cropVertical", value.coerceIn(0, 40))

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
        get() = getInt("quality", 60).coerceIn(10, 95)
        set(value) = putInt("quality", value.coerceIn(10, 95))

    /** Frames per second cap, 0 means as fast as the car allows */
    var maxFps: Int
        get() = getInt("maxFps", 0).coerceIn(0, 60)
        set(value) = putInt("maxFps", value.coerceIn(0, 60))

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

    /** Forget every tuning value, so the car's own geometry is used again */
    fun resetTuning() {
        prefs?.edit()?.clear()?.apply()
    }

    /** Store the car's reported geometry as the starting point for the sliders */
    fun seedDefaults(width: Int, height: Int, posX: Int, posY: Int) {
        if (!configured) {
            canvasWidth = width
            canvasHeight = height
            offsetX = posX
            offsetY = posY
            configured = true
        }
    }
}
