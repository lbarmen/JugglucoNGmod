package mod.watch.face

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.sin
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.mod.watch.face.FaceLabels
import tk.glucodata.mod.watch.face.FaceLayout
import tk.glucodata.mod.watch.face.FaceModel
import tk.glucodata.mod.watch.face.FacePainter
import tk.glucodata.mod.watch.face.FacePoint
import tk.glucodata.mod.watch.face.FacePumpIob
import tk.glucodata.mod.watch.face.FaceReading
import tk.glucodata.mod.watch.face.FaceSnapshot
import tk.glucodata.mod.watch.face.ModFaceSource

/**
 * JugglucoNGmod: the pictures of our watch face on the front page (`.github/README.md`, folder `mod/screenshots/`).
 * The face as [FacePainterTest] paints it, with English labels and made-up values only (no one's real glucose or
 * doses). Runs only with MOD_README_SHOTS_DIR set - otherwise skipped:
 * `MOD_README_SHOTS_DIR=<folder> mod/gradlew-mod.sh :Common:testWearDebugUnitTest --tests mod.watch.face.FaceReadmeShotsTest`
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS")
class FaceReadmeShotsTest {

    private val zone = ZoneId.of("UTC")
    private val now = LocalDateTime.of(2026, 11, 18, 19, 57).atZone(zone).toInstant().toEpochMilli()
    private val minute = 60_000L
    private val size = 600
    private val dir = System.getenv("MOD_README_SHOTS_DIR")?.takeIf { it.isNotBlank() }
    private lateinit var savedLocale: Locale

    @Before
    fun setUp() {
        savedLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() = Locale.setDefault(savedLocale)

    /** Six hours of one-minute readings by [curve] (minutes back -> mmol/L), as in [FacePainterTest]. */
    private fun scenario(curve: (Int) -> Float, rate: Float, forecast: ((Int) -> Float)?, ageSec: Int, iob: FacePumpIob?)
        : FaceSnapshot {
        val history = (360 downTo 1).map { back -> FacePoint(now - back * minute, curve(back)) }
        val last = history.last()
        val current = FaceReading(now - ageSec * 1000L, last.value, String.format(Locale.US, "%.1f", last.value), rate,
            ModFaceSource.trafficColor(last.value, true))
        val ahead = forecast?.let { f -> (5..120 step 5).map { FacePoint(now + it * minute, f(it)) } }.orEmpty()
        return FaceSnapshot(now, true, true, 3, current, history, history, 3.9f, 10f, 64, 81, ahead, pumpIob = iob)
    }

    private fun calm(back: Int) = 6.2f - 0.9f * sin(back / 23.0).toFloat()

    private fun inRange() = scenario(::calm, 0.3f, { 6.4f + it * 0.004f }, 45, FacePumpIob(23, now - 3 * minute))

    /** Painted as on the watch, outside the round screen transparent. */
    private fun shot(snapshot: FaceSnapshot, ambient: Boolean, name: String) {
        // the bitmap at 600 px; the front page shows it at 300 px, mod/screenshots/ keeps it scaled to 480
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val labels = FaceLabels.from(ApplicationProvider.getApplicationContext())
        val model = FaceModel.build(snapshot, zone, labels, ambient)
        val limits = ModFaceSource.limits(true)
        FacePainter().draw(Canvas(bitmap), size, size, model, true, ambient, showData = true, trial = false,
            traceColor = { ModFaceSource.trafficColor(it, true, limits) })
        val layout = FaceLayout.compute(size, size)
        val outside = Path().apply {
            addCircle(layout.centerX, layout.centerY, layout.radius, Path.Direction.CW)
            fillType = Path.FillType.INVERSE_WINDING
        }
        Canvas(bitmap).drawPath(outside, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        })
        File(dir!!).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun theFrontPagePictures() {
        assumeTrue("MOD_README_SHOTS_DIR not set", dir != null)
        shot(inRange(), ambient = false, name = "watch-face")
    }
}
