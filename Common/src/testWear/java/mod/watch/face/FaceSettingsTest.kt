package mod.watch.face

import android.app.Activity
import android.app.Application
import android.content.Context
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import tk.glucodata.mod.watch.PhoneBatteryStore
import tk.glucodata.mod.watch.face.FaceGraph
import tk.glucodata.mod.watch.face.FaceSettings
import tk.glucodata.mod.watch.face.FaceSettingsActivity
import tk.glucodata.mod.watch.face.FaceStyle

/**
 * JugglucoNGmod, watch block (parts 3b, 3c): the face's settings - graph hours 1 / 3 / 6, 3 by default, and since
 * 29.11.2026 the dim screen's brightness 70 / 80 / 90 / 100 %, 90 by default - and our editor of both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FaceSettingsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PhoneBatteryStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun nothingKeptIsThreeHours() {
        assertEquals(3, FaceSettings.hours(context))
    }

    @Test
    fun aKeptChoiceIsReadBackAndAnythingElseIsTheDefault() {
        FaceGraph.HOURS.forEach {
            assertTrue(FaceSettings.setHours(context, it))
            assertEquals(it, FaceSettings.hours(context))
        }
        FaceSettings.setHours(context, 12)
        assertEquals(FaceGraph.DEFAULT_HOURS, FaceSettings.hours(context))
        // a value put there by something else is sanitized on reading
        FaceSettings.prefs(context).edit().putInt(FaceSettings.KEY_GRAPH_HOURS, 0).commit()
        assertEquals(FaceGraph.DEFAULT_HOURS, FaceSettings.hours(context))
        FaceSettings.prefs(context).edit().putString(FaceSettings.KEY_GRAPH_HOURS, "6h").commit()
        assertEquals(FaceGraph.DEFAULT_HOURS, FaceSettings.hours(context))
    }

    @Test
    fun theLabelsFollowTheHours() {
        assertEquals(listOf("1 hour", "3 hours", "6 hours"), FaceSettings.labels(context))
    }

    @Test
    fun nothingKeptIsNinetyPercentAndAKeptBrightnessIsReadBack() {
        assertEquals(90, FaceSettings.ambientPercent(context))
        FaceStyle.AMBIENT_PERCENTS.forEach {
            assertTrue(FaceSettings.setAmbientPercent(context, it))
            assertEquals(it, FaceSettings.ambientPercent(context))
        }
        FaceSettings.setAmbientPercent(context, 50)
        assertEquals(FaceStyle.DEFAULT_AMBIENT_PERCENT, FaceSettings.ambientPercent(context))
        // a value put there by something else is sanitized on reading
        FaceSettings.prefs(context).edit().putInt(FaceSettings.KEY_AMBIENT_PERCENT, 7).commit()
        assertEquals(FaceStyle.DEFAULT_AMBIENT_PERCENT, FaceSettings.ambientPercent(context))
        FaceSettings.prefs(context).edit().putString(FaceSettings.KEY_AMBIENT_PERCENT, "70").commit()
        assertEquals(FaceStyle.DEFAULT_AMBIENT_PERCENT, FaceSettings.ambientPercent(context))
        // the two settings are kept apart
        FaceSettings.prefs(context).edit().clear().commit()
        FaceSettings.setAmbientPercent(context, 70)
        assertEquals(3, FaceSettings.hours(context))
        FaceSettings.setHours(context, 6)
        assertEquals(70, FaceSettings.ambientPercent(context))
    }

    @Test
    fun theBrightnessLabelsFollowThePercents() {
        assertEquals(listOf("70%", "80%", "90%", "100%"), FaceSettings.ambientLabels(context))
    }

    @Test
    fun theEditorShowsBothSettingsWithTheKeptChoicesChecked() {
        FaceSettings.setHours(context, 6)
        FaceSettings.setAmbientPercent(context, 70)
        val activity = Robolectric.buildActivity(FaceSettingsActivity::class.java).setup().get()
        val root = activity.window.decorView
        val groups = findAll(root, RadioGroup::class.java)
        assertEquals(2, groups.size)
        val hours = findAll(groups[0], RadioButton::class.java)
        assertEquals(listOf("1 hour", "3 hours", "6 hours"), hours.map { it.text.toString() })
        assertEquals(listOf(false, false, true), hours.map { it.isChecked })
        val dim = findAll(groups[1], RadioButton::class.java)
        assertEquals(listOf("70%", "80%", "90%", "100%"), dim.map { it.text.toString() })
        assertEquals(listOf(true, false, false, false), dim.map { it.isChecked })
        val texts = findAll(root, TextView::class.java).filter { it !is RadioButton }.map { it.text.toString() }
        val ours = listOf("Graph hours", "How many hours the glucose graph shows", "Dim screen brightness",
            "How bright the face stays while the watch screen is dimmed")
        // in this order (a window title may stand before them)
        assertEquals(texts.toString(), ours, texts.filter { it in ours })
        assertFalse(activity.isFinishing)
        // the rotary input scrolls: the scroll view takes the focus before the radio buttons (critic 29.11)
        val scroll = findAll(root, android.widget.ScrollView::class.java).single()
        assertTrue(scroll.isFocusableInTouchMode)
        assertEquals(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS, scroll.descendantFocusability)
    }

    @Test
    fun theEditorWithNothingKeptChecksTheDefaults() {
        val activity = Robolectric.buildActivity(FaceSettingsActivity::class.java).setup().get()
        val root = activity.window.decorView
        assertTrue(root.findViewWithTag<RadioButton>(FaceSettings.KEY_GRAPH_HOURS + 3).isChecked)
        assertTrue(root.findViewWithTag<RadioButton>(FaceSettings.KEY_AMBIENT_PERCENT + 90).isChecked)
    }

    @Test
    fun aTapKeepsTheChoiceAndLeavesTheEditorOpenForTheOther() {
        // 29.11.2026: two settings - a tap no longer closes the editor (swipe or back does)
        val activity = Robolectric.buildActivity(FaceSettingsActivity::class.java).setup().get()
        val root = activity.window.decorView
        root.findViewWithTag<RadioButton>(FaceSettings.KEY_GRAPH_HOURS + 1).performClick()
        assertEquals(1, FaceSettings.hours(context))
        assertFalse(activity.isFinishing)
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        root.findViewWithTag<RadioButton>(FaceSettings.KEY_AMBIENT_PERCENT + 100).performClick()
        assertEquals(100, FaceSettings.ambientPercent(context))
        assertEquals(1, FaceSettings.hours(context))
        assertFalse(activity.isFinishing)
        root.findViewWithTag<RadioButton>(FaceSettings.KEY_AMBIENT_PERCENT + 70).performClick()
        assertEquals(70, FaceSettings.ambientPercent(context))
        assertTrue(root.findViewWithTag<RadioButton>(FaceSettings.KEY_AMBIENT_PERCENT + 70).isChecked)
        assertFalse(root.findViewWithTag<RadioButton>(FaceSettings.KEY_AMBIENT_PERCENT + 100).isChecked)
    }

    @Test
    fun theFaceHearsTheChange() {
        val heard = mutableListOf<String?>()
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key -> heard += key }
        FaceSettings.prefs(context).registerOnSharedPreferenceChangeListener(listener)
        FaceSettings.setHours(context, 1)
        FaceSettings.setAmbientPercent(context, 80)
        FaceSettings.prefs(context).unregisterOnSharedPreferenceChangeListener(listener)
        assertEquals(listOf(FaceSettings.KEY_GRAPH_HOURS, FaceSettings.KEY_AMBIENT_PERCENT), heard)
    }

    private fun <T : android.view.View> findAll(view: android.view.View, type: Class<T>): List<T> {
        val found = mutableListOf<T>()
        if (type.isInstance(view)) found += type.cast(view)!!
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) found += findAll(view.getChildAt(i), type)
        }
        return found
    }
}
