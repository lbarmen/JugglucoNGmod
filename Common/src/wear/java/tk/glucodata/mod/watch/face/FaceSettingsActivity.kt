package tk.glucodata.mod.watch.face

import android.app.Activity
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import tk.glucodata.R
import tk.glucodata.mod.watch.ModWatchLog

/**
 * JugglucoNGmod, watch block (part 3c): our own small editor of the watch face ([FaceSettings]), opened from the
 * watch's app list as "Watch face" (its own launcher entry, part 3c2; "Graph hours" until 29.11.2026). The face has no
 * "Customise" (no `wearableConfigurationAction`, Common/src/wearMod/AndroidManifest.xml): upstream's
 * `androidx.wear.watchface.editor.action.WATCH_FACE_EDITOR` would open their `WatchFaceConfigActivity`, and Wear OS
 * leaves a face with any other action out of the picker (seen on the watch 18.11.2026).
 *
 * A plain [Activity] with views made in code (no layout file, no Compose), two blocks one under the other, each a title,
 * a line of explanation and its choices: "graph hours" 1 / 3 / 6 h and, since 29.11.2026, "dim screen brightness"
 * 70 / 80 / 90 / 100 %. A tap keeps the choice at once and leaves the editor open, so both can be set in one visit
 * (until 29.11 a tap closed it - there was one setting); swipe or back closes it. The face, in the same process, hears
 * the change and draws with it (the dim brightness at its next dim frame). The list scrolls by touch and by the
 * watch's rotary input (the scroll view takes the focus). Declared only in the `mod` build's manifest.
 */
class FaceSettingsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(build())
        } catch (t: Throwable) {
            ModWatchLog.w("face settings failed: ${t.javaClass.simpleName}")
            finish()
        }
    }

    /** Keeps [hours]; `RESULT_OK` once a choice was written. */
    internal fun choose(hours: Int) = keep { FaceSettings.setHours(applicationContext, hours) }

    /** Keeps the dim mode's brightness [percent]; `RESULT_OK` once a choice was written. */
    internal fun chooseAmbient(percent: Int) = keep { FaceSettings.setAmbientPercent(applicationContext, percent) }

    private fun keep(write: () -> Boolean) {
        try {
            if (write()) setResult(RESULT_OK)
            else ModWatchLog.w("face settings not written")
        } catch (t: Throwable) {
            ModWatchLog.w("face settings not kept: ${t.javaClass.simpleName}")
        }
    }

    private fun build(): View {
        val side = (minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 0.14f).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(side, side, side, side)
        }
        column.addView(text(R.string.mod_watch_face_graph_setting, 17f))
        column.addView(text(R.string.mod_watch_face_graph_setting_description, 13f))
        column.addView(choices(FaceSettings.labels(this), FaceGraph.HOURS, FaceSettings.hours(this),
            FaceSettings.KEY_GRAPH_HOURS) { choose(it) })
        column.addView(text(R.string.mod_watch_face_ambient_setting, 17f).apply { setPadding(0, side / 2, 0, 0) })
        column.addView(text(R.string.mod_watch_face_ambient_setting_description, 13f))
        column.addView(choices(FaceSettings.ambientLabels(this), FaceStyle.AMBIENT_PERCENTS,
            FaceSettings.ambientPercent(this), FaceSettings.KEY_AMBIENT_PERCENT) { chooseAmbient(it) })
        return ScrollView(this).apply {
            isFillViewport = true
            // the rotary input (the watch's touch bezel) goes to the focused view: the scroll view takes the focus
            // itself, before any radio button, and draws no focus frame
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            defaultFocusHighlightEnabled = false
            addView(column)
            post { requestFocus() }
        }
    }

    /** A group of radio buttons, [current] checked; each tagged [tagKey] + its value (the tests find them so). */
    private fun choices(
        labels: List<String>,
        values: List<Int>,
        current: Int,
        tagKey: String,
        onChoose: (Int) -> Unit,
    ): RadioGroup {
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val minHeight = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 48f, resources.displayMetrics).toInt()
        labels.zip(values).forEach { (label, value) ->
            val button = RadioButton(this).apply {
                id = View.generateViewId()
                tag = tagKey + value
                text = label
                textSize = 16f
                this.minHeight = minHeight
                setOnClickListener { onChoose(value) }
            }
            group.addView(button)
            if (value == current) group.check(button.id)
        }
        return group
    }

    private fun text(resId: Int, size: Float) = TextView(this).apply {
        setText(resId)
        textSize = size
        gravity = Gravity.CENTER
    }
}
