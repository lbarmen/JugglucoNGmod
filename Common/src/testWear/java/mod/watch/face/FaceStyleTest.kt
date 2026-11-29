package mod.watch.face

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.mod.watch.face.FaceIcons
import tk.glucodata.mod.watch.face.FaceStyle

/** JugglucoNGmod, watch block (part 3b): the face's colours and line weights, normal and dim (ambient). */
class FaceStyleTest {

    private val normal = FaceStyle.of(ambient = false)
    private val ambient = FaceStyle.of(ambient = true)

    private fun brightness(color: Int) = ((color shr 16) and 0xFF) + ((color shr 8) and 0xFF) + (color and 0xFF)

    @Test
    fun theBackgroundIsAlwaysBlack() {
        assertEquals(FaceStyle.BLACK, normal.background)
        assertEquals(FaceStyle.BLACK, ambient.background)
    }

    @Test
    fun ambientKeepsTheWholePictureDimmedAndWithThinnerLines() {
        // part 7l, the owner glances at the dim mode all day: the graph's labels there too, dimmed as the rest
        assertNotNull(normal.hourLabel)
        assertEquals(FaceStyle.dim(normal.hourLabel!!, ambient.ambientShare), ambient.hourLabel)
        // part 7l: the forecast as well - dimmed as the rest, thinner
        assertNotNull(normal.forecast)
        assertEquals(FaceStyle.dim(normal.forecast!!, ambient.ambientShare), ambient.forecast)
        assertTrue(brightness(ambient.forecast!!) < brightness(normal.forecast!!))
        assertTrue(ambient.forecastWidth < normal.forecastWidth && ambient.forecastWidth > 0f)
        assertTrue(ambient.dotRadius < normal.dotRadius)
        assertTrue(ambient.rangeLineWidth < normal.rangeLineWidth)
        assertTrue(ambient.arrowStroke < normal.arrowStroke)
        assertTrue(ambient.dotRadius > 0f && ambient.rangeLineWidth > 0f && ambient.arrowStroke > 0f)
    }

    @Test
    fun everyAmbientColourIsDimmer() {
        val pairs = listOf(
            normal.time to ambient.time, normal.secondary to ambient.secondary, normal.age to ambient.age,
            normal.ageAlarm to ambient.ageAlarm, normal.neutral to ambient.neutral,
            normal.rangeLine to ambient.rangeLine, normal.mark to ambient.mark,
            normal.battery to ambient.battery, normal.batteryLow to ambient.batteryLow,
        )
        pairs.forEach { (n, a) -> assertTrue("$n vs $a", brightness(a) < brightness(n)) }
        val green = 0xFF33CC66.toInt()
        assertEquals(green, normal.valueColor(green))
        assertTrue(brightness(ambient.valueColor(green)) < brightness(green))
        assertTrue(brightness(ambient.traceColor(green)) < brightness(green))
    }

    @Test
    fun theDimNumberIsRegularAndTheWholeDimPictureHasOneShare() {
        // part 7c, critic 7, S2: the largest lit area of the always-on screen - regular weight
        assertTrue(normal.valueBold)
        assertFalse(ambient.valueBold)
        val green = 0xFF33CC66.toInt()
        // 29.11.2026, the owner: one share for the number, the arrow, the dots and the rest (90 % until chosen)
        assertEquals(FaceStyle.DEFAULT_AMBIENT_PERCENT / 100f, ambient.ambientShare)
        assertEquals(FaceStyle.dim(green, ambient.ambientShare), ambient.valueColor(green))
        assertEquals(ambient.valueColor(green), ambient.arrowColor(green))
        assertEquals(ambient.valueColor(green), ambient.traceColor(green))
        assertEquals(FaceStyle.dim(normal.time, ambient.ambientShare), ambient.time)
        assertTrue(brightness(ambient.arrowColor(green)) < brightness(green))
        assertEquals(green, normal.arrowColor(green))
        assertEquals(green, normal.traceColor(green))
        assertEquals(normal.neutral, normal.arrowColor(null))
        assertEquals(1f, normal.ambientShare)
    }

    @Test
    fun eachBrightnessChoiceDimsEveryColourByItsShare() {
        assertEquals(listOf(70, 80, 90, 100), FaceStyle.AMBIENT_PERCENTS)
        assertEquals(90, FaceStyle.DEFAULT_AMBIENT_PERCENT)
        val green = 0xFF33CC66.toInt()
        val styles = FaceStyle.AMBIENT_PERCENTS.map { FaceStyle.of(ambient = true, ambientPercent = it) }
        styles.zip(FaceStyle.AMBIENT_PERCENTS).forEach { (style, percent) ->
            val share = percent / 100f
            assertTrue(style.ambient)
            assertFalse(style.valueBold)
            assertEquals(share, style.ambientShare)
            val pairs = listOf(
                normal.time to style.time, normal.secondary to style.secondary, normal.age to style.age,
                normal.ageAlarm to style.ageAlarm, normal.neutral to style.neutral, normal.rangeLine to style.rangeLine,
                normal.mark to style.mark, normal.hourLine to style.hourLine, normal.hourLabel!! to style.hourLabel!!,
                normal.forecast!! to style.forecast!!, normal.battery to style.battery,
                normal.batteryLow to style.batteryLow, normal.batteryWarn to style.batteryWarn,
                normal.iobFresh to style.iobFresh, normal.iobStale to style.iobStale, normal.agePale to style.agePale,
                green to style.valueColor(green), green to style.arrowColor(green), green to style.traceColor(green),
            )
            pairs.forEach { (n, s) -> assertEquals("$percent %", FaceStyle.dim(n, share), s) }
            // thinner lines whatever the share
            assertTrue(style.dotRadius < normal.dotRadius && style.rangeLineWidth < normal.rangeLineWidth)
        }
        // brighter with every step; 100 % - the normal colours
        styles.zipWithNext().forEach { (a, b) -> assertTrue(brightness(a.time) < brightness(b.time)) }
        val full = FaceStyle.of(ambient = true, ambientPercent = 100)
        assertEquals(normal.time, full.time)
        assertEquals(green, full.valueColor(green))
        // a share nobody offers is the default; the normal mode has no share
        for (odd in listOf(0, 55, 75, 101, -1)) assertEquals(ambient, FaceStyle.of(ambient = true, ambientPercent = odd))
        assertEquals(normal, FaceStyle.of(ambient = false, ambientPercent = 70))
        assertEquals(90, FaceStyle.sanitizeAmbientPercent(75))
        assertEquals(80, FaceStyle.sanitizeAmbientPercent(80))
    }

    @Test
    fun batteriesRedUnder30YellowUnder50ElseGrey() {
        // part 7c, the owner's word
        for (style in listOf(normal, ambient)) {
            assertEquals(style.batteryLow, style.batteryColor(0))
            assertEquals(style.batteryLow, style.batteryColor(29))
            assertEquals(style.batteryWarn, style.batteryColor(30))
            assertEquals(style.batteryWarn, style.batteryColor(49))
            assertEquals(style.battery, style.batteryColor(50))
            assertEquals(style.battery, style.batteryColor(100))
        }
        assertTrue(brightness(ambient.batteryWarn) < brightness(normal.batteryWarn))
        val warn = normal.batteryWarn
        assertTrue(((warn shr 16) and 0xFF) > 200 && ((warn shr 8) and 0xFF) > 150 && (warn and 0xFF) < 120)
        // a known battery is shown in both modes (part 7j), an unknown one in neither
        assertTrue(FaceIcons.shown(29, ambient = true) && FaceIcons.shown(30, ambient = true))
        assertTrue(FaceIcons.shown(100, ambient = true))
        assertTrue(FaceIcons.shown(30, ambient = false) && FaceIcons.shown(100, ambient = false))
        assertFalse(FaceIcons.shown(null, ambient = false))
        assertFalse(FaceIcons.shown(null, ambient = true))
        assertFalse(FaceIcons.shown(101, ambient = true))
    }

    @Test
    fun theAgeAlarmAndALowBatteryAreRed() {
        for (c in listOf(normal.ageAlarm, normal.batteryLow)) {
            assertTrue(((c shr 16) and 0xFF) > 200 && ((c shr 8) and 0xFF) < 120 && (c and 0xFF) < 120)
        }
    }

    @Test
    fun noRangeColourGivesTheNeutralTone() {
        assertEquals(normal.neutral, normal.valueColor(null))
        assertEquals(ambient.neutral, ambient.valueColor(null))
    }

    @Test
    fun dimScalesChannelsAndKeepsAlpha() {
        // rounded to the nearest: 255 -> 128, 127 -> 64, 63 -> 32
        assertEquals(0xFF804020.toInt(), FaceStyle.dim(0xFFFF7F3F.toInt(), 0.5f))
        assertEquals(0x80000000.toInt(), FaceStyle.dim(0x80FFFFFF.toInt(), 0f))
        assertEquals(0xFFFFFFFF.toInt(), FaceStyle.dim(0xFFFFFFFF.toInt(), 1.5f))
    }

    @Test
    fun rangeLabelsAsTheAppWritesValues() {
        assertEquals("10,0", FaceStyle.rangeLabel(10f, true, Locale.forLanguageTag("ru-RU")))
        assertEquals("3.9", FaceStyle.rangeLabel(3.9f, true, Locale.US))
        assertEquals("180", FaceStyle.rangeLabel(180f, false, Locale.US))
    }
}
