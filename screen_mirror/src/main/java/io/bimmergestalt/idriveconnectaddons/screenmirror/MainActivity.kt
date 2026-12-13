package io.bimmergestalt.idriveconnectaddons.screenmirror

import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import io.bimmergestalt.idriveconnectaddons.screenmirror.databinding.ActivityMainBinding

const val TAG = "ScreenMirroring"

class MainActivity : AppCompatActivity() {
    val controller by lazy { MainController(this) }
    val viewModel by viewModels<MainModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MirrorSettings.init(this)

        val binding = ActivityMainBinding.inflate(layoutInflater)
        binding.lifecycleOwner = this
        binding.controller = controller
        binding.viewModel = viewModel
        setContentView(binding.root)

        buildTuningControls(binding.tuningContainer)

        binding.resetButton.setOnClickListener {
            MirrorSettings.resetTuning()
            binding.tuningContainer.removeAllViews()
            buildTuningControls(binding.tuningContainer)
        }

        FrameStats.summary.observe(this) { binding.statsSummary.text = it }
        FrameStats.geometry.observe(this) { binding.statsGeometry.text = it }
    }

    override fun onResume() {
        super.onResume()
        viewModel.updatePermissions(this)
    }

    /**
     * Everything here takes effect on the next frame,
     * so the picture can be lined up while sitting in the car.
     */
    private fun buildTuningControls(container: LinearLayout) {
        addSlider(container, getString(R.string.lbl_canvas_width), 320, 1600,
            { MirrorSettings.canvasWidth },
            { MirrorSettings.canvasWidth = it })
        addSlider(container, getString(R.string.lbl_canvas_height), 240, 900,
            { MirrorSettings.canvasHeight },
            { MirrorSettings.canvasHeight = it })
        addSlider(container, getString(R.string.lbl_offset_x), -600, 600,
            { MirrorSettings.offsetX }, { MirrorSettings.offsetX = it })
        addSlider(container, getString(R.string.lbl_offset_y), -600, 600,
            { MirrorSettings.offsetY }, { MirrorSettings.offsetY = it })
        addSlider(container, getString(R.string.lbl_crop_left), 0, 600,
            { MirrorSettings.cropLeft }, { MirrorSettings.cropLeft = it }, " px")
        addSlider(container, getString(R.string.lbl_crop_right), 0, 600,
            { MirrorSettings.cropRight }, { MirrorSettings.cropRight = it }, " px")
        addSlider(container, getString(R.string.lbl_crop_top), 0, 400,
            { MirrorSettings.cropTop }, { MirrorSettings.cropTop = it }, " px")
        addSlider(container, getString(R.string.lbl_crop_bottom), 0, 400,
            { MirrorSettings.cropBottom }, { MirrorSettings.cropBottom = it }, " px")
        addSlider(container, getString(R.string.lbl_detail), 20, 100,
            { MirrorSettings.scale }, { MirrorSettings.scale = it }, "%")
        addSlider(container, getString(R.string.lbl_quality), 10, 95,
            { MirrorSettings.quality }, { MirrorSettings.quality = it })
        addSwitch(container, getString(R.string.lbl_adaptive),
            { MirrorSettings.adaptiveQuality }, { MirrorSettings.adaptiveQuality = it })
        addSlider(container, getString(R.string.lbl_moving_quality), 10, 95,
            { MirrorSettings.movingQuality }, { MirrorSettings.movingQuality = it })
        addSwitch(container, getString(R.string.lbl_auto_fps),
            { MirrorSettings.autoFps }, { MirrorSettings.autoFps = it })
        addSlider(container, getString(R.string.lbl_max_fps), 0, 25,
            { MirrorSettings.maxFps }, { MirrorSettings.maxFps = it })
        addSlider(container, getString(R.string.lbl_in_flight), 1, 3,
            { MirrorSettings.inFlight }, { MirrorSettings.inFlight = it })
    }

    private fun addSlider(container: LinearLayout, label: String, min: Int, max: Int,
                          getter: () -> Int, setter: (Int) -> Unit, unit: String = "") {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, 8, 0, 8)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val name = TextView(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val value = TextView(this).apply {
            gravity = Gravity.END
            text = formatValue(getter(), unit)
        }
        header.addView(name)
        header.addView(value)

        val slider = SeekBar(this).apply {
            this.max = max - min
            progress = (getter().coerceIn(min, max)) - min
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val newValue = min + progress
                value.text = formatValue(newValue, unit)
                if (fromUser) {
                    setter(newValue)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        row.addView(header)
        row.addView(slider)
        container.addView(row)
    }

    private fun addSwitch(container: LinearLayout, label: String,
                          getter: () -> Boolean, setter: (Boolean) -> Unit) {
        val toggle = SwitchCompat(this).apply {
            text = label
            isChecked = getter()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, 16, 0, 16)
            setOnCheckedChangeListener { _, checked -> setter(checked) }
        }
        container.addView(toggle)
    }

    private fun formatValue(value: Int, unit: String): String {
        return if (value == 0 && unit.isEmpty()) "0" else "$value$unit"
    }
}
