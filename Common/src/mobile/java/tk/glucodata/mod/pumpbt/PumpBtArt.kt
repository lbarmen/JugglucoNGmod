package tk.glucodata.mod.pumpbt

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

/**
 * JugglucoNGmod, pump over Bluetooth: the picture of the setup screen (window of 02.12, like the sensor picture of
 * upstream's wizards) - a pump with its screen and button, its tube, a phone tilted beside it with the Bluetooth mark,
 * radio arcs between them; [paired] adds a green check. Drawn here in the theme's colours (no resource file), on a
 * 260 x 150 grid.
 */
@Composable
internal fun PumpArt(paired: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val blob = scheme.primaryContainer
    val blob2 = scheme.primary.copy(alpha = if (dark) 0.28f else 0.16f)
    val dev = if (dark) Color(0xFFEEF0F5) else Color.White
    val dev2 = if (dark) Color(0xFFC9CDD8) else Color(0xFFE6E8F0)
    val line = if (dark) Color(0xFF9EA3B0) else Color(0xFFC9CCD6)
    val screen = if (dark) Color(0xFF1C1F26) else Color(0xFF2A2E38)
    val primary = scheme.primary
    val ok = if (dark) Color(0xFF9AD7A6) else Color(0xFF2E6B3E)
    val bg = scheme.surface
    Canvas(modifier.size(250.dp, 144.dp)) {
        val k = size.width / 260f
        withTransform({ scale(k, k, pivot = Offset.Zero) }) {
            drawOval(blob, Offset(16f, 42f), Size(224f, 100f))
            drawOval(blob2, Offset(38f, 121f), Size(116f, 14f))
            // tube
            val tube = Path().apply {
                moveTo(150f, 104f)
                cubicTo(168f, 110f, 176f, 122f, 172f, 134f)
            }
            drawPath(tube, line, style = Stroke(4f, cap = StrokeCap.Round))
            // pump body
            drawRoundRect(
                Brush.verticalGradient(listOf(dev, dev2), startY = 50f, endY = 126f),
                Offset(44f, 50f), Size(104f, 76f), CornerRadius(20f),
            )
            drawRoundRect(line, Offset(44f, 50f), Size(104f, 76f), CornerRadius(20f), style = Stroke(1.5f))
            drawRoundRect(screen, Offset(56f, 62f), Size(50f, 32f), CornerRadius(6f))
            val curve = Path().apply {
                moveTo(62f, 86f); lineTo(70f, 78f); lineTo(76f, 83f); lineTo(85f, 72f); lineTo(94f, 81f)
            }
            drawPath(curve, Color(0xFF8FB4FF), style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawCircle(dev, 13f, Offset(126f, 98f))
            drawCircle(line, 13f, Offset(126f, 98f), style = Stroke(1.5f))
            drawCircle(dev2, 5f, Offset(126f, 98f))
            // radio arcs
            arc(primary.copy(alpha = 0.8f), 151f, 77f, 10f)
            arc(primary.copy(alpha = 0.8f), 150f, 77f, 19f)
            // phone
            rotate(14f, pivot = Offset(210f, 72f)) {
                drawRoundRect(dev, Offset(184f, 18f), Size(54f, 104f), CornerRadius(12f))
                drawRoundRect(screen, Offset(184f, 18f), Size(54f, 104f), CornerRadius(12f), style = Stroke(5f))
                drawCircle(screen, 2.4f, Offset(211f, 30f))
                drawRoundRect(primary.copy(alpha = 0.9f), Offset(198f, 58f), Size(26f, 26f), CornerRadius(7f))
                bluetoothMark(Color.White, Offset(211f, 71f), 13f)
            }
            if (paired) {
                drawCircle(bg, 19f, Offset(214f, 26f))
                drawCircle(ok, 16f, Offset(214f, 26f))
                val check = Path().apply {
                    moveTo(206f, 26f); lineTo(212f, 32f); lineTo(223f, 20f)
                }
                drawPath(check, bg, style = Stroke(3.2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

/** A radio arc opening to the right: a quarter of the circle of radius [r] centred on ([x], [y]). */
private fun DrawScope.arc(color: Color, x: Float, y: Float, r: Float) {
    drawArc(
        color, startAngle = -45f, sweepAngle = 90f, useCenter = false,
        topLeft = Offset(x - r, y - r), size = Size(2 * r, 2 * r),
        style = Stroke(2.4f, cap = StrokeCap.Round),
    )
}

/** The Bluetooth rune in a box of height [h] centred on [c]. */
private fun DrawScope.bluetoothMark(color: Color, c: Offset, h: Float) {
    val u = h / 4f
    val p = Path().apply {
        moveTo(c.x - u, c.y - u)
        lineTo(c.x + u, c.y + u)
        lineTo(c.x, c.y + 2 * u)
        lineTo(c.x, c.y - 2 * u)
        lineTo(c.x + u, c.y - u)
        lineTo(c.x - u, c.y + u)
    }
    drawPath(p, color, style = Stroke(1.4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** The pump card's link mark: three arcs right of the Bluetooth glyph, lit while the pump is connected. */
@Composable
internal fun LinkWaves(lit: Boolean, modifier: Modifier = Modifier) {
    val color = if (lit) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier.size(10.dp, 18.dp)) {
        val k = size.height / 20f
        withTransform({ scale(k, k, pivot = Offset.Zero) }) {
            for (r in listOf(3.5f, 6.5f, 9.5f)) {
                drawArc(
                    color, startAngle = -50f, sweepAngle = 100f, useCenter = false,
                    topLeft = Offset(0f - r, 10f - r), size = Size(2 * r, 2 * r),
                    style = Stroke(1.6f, cap = StrokeCap.Round),
                )
            }
        }
    }
}
