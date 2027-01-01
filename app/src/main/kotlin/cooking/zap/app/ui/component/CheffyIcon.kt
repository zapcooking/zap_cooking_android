package cooking.zap.app.ui.component

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cooking.zap.app.cheffy.Cheffy

/**
 * Cheffy — Zap Cooking's kitchen companion: a white toque with a big Zap bolt
 * over a plain, winking face. A port of the web `CheffyIcon.svelte`, built from
 * its exact SVG path data (viewBox 0 0 64 64) via [PathParser] so the two match
 * at any size.
 *
 * It is one drawing at every size, so keep it simple — it's mostly seen at
 * 20–28dp. Every mood winks and smiles except [Cheffy.Expression.CONCERNED].
 */
@Composable
fun CheffyIcon(
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    expression: Cheffy.Expression = Cheffy.Expression.NEUTRAL,
) {
    val concerned = expression == Cheffy.Expression.CONCERNED

    Canvas(modifier = modifier.size(size)) {
        val s = this.size.minDimension / 64f
        withTransform({ scale(s, s, pivot = Offset.Zero) }) {
            // Outline (a stroke behind the fills), then flat fills.
            drawPath(HEAD, color = INK, style = OUTLINE)
            drawPath(BAND, color = INK, style = OUTLINE)
            drawPath(CROWN, color = INK, style = OUTLINE)
            drawPath(HEAD, color = SKIN)
            drawPath(CROWN, color = Color.White)
            drawPath(BAND, color = Color.White)
            // Brim: carries the outline across between hat and face.
            drawLine(INK, start = Offset(17f, 33.7f), end = Offset(47f, 33.7f), strokeWidth = 2.2f)

            withTransform({
                translate(32f, 18.4f)
                scale(0.1447f, 0.1258f, pivot = Offset.Zero)
                translate(-190.8f, -191.4f)
            }) {
                drawPath(BOLT, color = ZAP_ORANGE)
            }

            drawCircle(INK, radius = 2.8f, center = Offset(24.4f, 42.6f))
            if (concerned) {
                drawCircle(INK, radius = 2.8f, center = Offset(39.6f, 42.6f))
                drawPath(FROWN, color = INK, style = FACE_LINE)
            } else {
                drawPath(WINK, color = INK, style = FACE_LINE)
                drawPath(SMILE, color = INK, style = FACE_LINE)
            }
        }
    }
}

private val INK = Color(0xFF3A2415)
private val SKIN = Color(0xFFF8CDA6)

// Fixed Zap orange, not the theme primary: many accents are too pale to see
// on the white toque.
private val ZAP_ORANGE = Color(0xFFEC4700)

private val OUTLINE = Stroke(width = 4.4f, join = StrokeJoin.Round)
private val FACE_LINE = Stroke(width = 2.8f, cap = StrokeCap.Round)

private fun parse(d: String): Path = PathParser().parsePathString(d).toPath()

// All paths are parsed ONCE at class-load (viewBox 0 0 64 64). CheffyIcon can
// render in lists (drawer, pending bubble), so we never re-allocate a
// PathParser per draw. The parsed Paths are only read, never mutated.
private val HEAD = parse(
    "M14 45.3 C14 37.84 20.04 31.8 27.5 31.8 H36.5 " +
        "C43.96 31.8 50 37.84 50 45.3 V46.3 C50 53.76 43.96 59.8 36.5 59.8 " +
        "H27.5 C20.04 59.8 14 53.76 14 46.3 Z",
)
private val BAND = parse("M17 25.8 H47 V32.6 H17 Z")
private val CROWN = parse(
    "M15.63 26.6 A8.4 8.4 0 0 1 22.43 11.29 A10 10 0 0 1 41.57 11.29 A8.4 8.4 0 0 1 48.37 26.6 Z",
)
private val WINK = parse("M36 43.8 Q39.6 39.8 43.2 43.8")
private val SMILE = parse("M27.4 51 Q32 56 36.6 51")
private val FROWN = parse("M27.4 54 Q32 49.4 36.6 54")

// The brand mark's bolt (382×382 space); drawn 24 units tall and 15% wider
// than the logo so it stays readable at small sizes.
private val BOLT = parse(
    "M256.47 170.22C255.44 168.04 253.31 166.69 250.9 166.69H208.99L208.79 166.43" +
        "L225.04 103.91C225.78 101.04 224.51 98.2101 221.87 96.8701" +
        "C219.23 95.5301 216.2 96.1601 214.32 98.4501L125.94 206.16" +
        "C124.41 208.02 124.1 210.53 125.13 212.7C126.16 214.88 128.29 216.23 130.7 216.23H172.61" +
        "L172.81 216.49L156.56 279.01C155.82 281.88 157.09 284.71 159.73 286.05" +
        "C160.65 286.52 161.62 286.75 162.57 286.75C164.34 286.75 166.06 285.96 167.28 284.47" +
        "L255.66 176.76C257.19 174.9 257.5 172.39 256.47 170.22Z",
)
