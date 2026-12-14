package com.example.adas

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.core.graphics.PathParser
import com.example.adas.theme.AdasTheme
import com.example.adas.theme.LightAdasColors
import kotlin.random.Random

/** Original dashboard illustration in a 400 by 360 viewport. */
@Composable
internal fun RoadScene(modifier: Modifier) {
    val bg = AdasTheme.colors.background
    val day = AdasTheme.colors == LightAdasColors
    val paths = remember { mutableMapOf<String, Path>() }
    Canvas(modifier.clipToBounds()) {
        val scale = minOf(size.width / 400f, size.height / 360f)
        val left = (size.width - 400 * scale) * .5f
        val top = (size.height - 360 * scale) * .5f
        withTransform({ translate(left, top); scale(scale, scale, Offset.Zero); clipRect(0f, 0f, 400f, 360f) }) {
            fun path(d: String) = paths.getOrPut(d) { PathParser.createPathFromPathData(d).asComposePath() }
            fun fill(d: String, color: Color) = drawPath(path(d), color)
            fun line(d: String, color: Color, width: Float = 1f) =
                drawPath(path(d), color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
            val sky = if (day) Color(0xFF97D1DD) else Color(0xFF285873)
            val horizon = if (day) Color(0xFFFFECD0) else Color(0xFFF4B28A)
            drawRect(Brush.verticalGradient(0f to bg, .46f to sky, .75f to Color(0xFF91B9BC),
                .98f to horizon, endY = 163f), size = Size(400f, 180f))
            val sun = Offset(255f, 119f)
            drawCircle(Brush.radialGradient(listOf(Color(0xFFFFCB8E), Color.Transparent),
                sun, 98f), 98f, sun)
            drawCircle(Color(0xFFFFEFD2), 29f, sun)
            if (!day) {
                val rng = Random(15)
                repeat(75) {
                    drawCircle(Color.White.copy(alpha = rng.nextFloat() * .55f), rng.nextFloat() * .7f,
                        Offset(rng.nextFloat() * 400, rng.nextFloat() * 88))
                }
            }
            fill("M0 66 L58 125 L107 103 L131 122 L153 112 L203 142 L218 136 L238 144 L299 112 L331 123 L400 76 V175 H0Z", Color(0xFF809AA4))
            fill("M82 119L107 103L131 122L107 110L110 115L100 111Z M265 130L299 112L316 118L300 117L292 122L295 118Z", Color(0xFFB6C8CB))
            fill("M0 100 L54 88 L91 125 L124 131 L166 146 L197 150 L228 153 L270 143 L313 121 L340 130 L400 90 V176 H0Z", Color(0xFF486979))
            fill("M0 95L27 113L57 116L107 147L168 158L207 160L259 154L298 142L341 139L400 98V181H0Z", Color(0xFF264657))
            fill("M0 127Q91 159 206 164Q314 159 400 124V223H0Z", Color(0xFF102C39))
            val rng = Random(84)
            for (i in 0 until 150) {
                val x = rng.nextFloat() * 400
                val edge = kotlin.math.abs(200 - x) / 200
                val y = 166 - 32 * edge * edge
                val h = (3 + rng.nextFloat() * 38) * edge * edge
                val tree = Path().apply {
                    moveTo(x, y - h)
                    lineTo(x - h * .21f, y + 4)
                    lineTo(x + h * .21f, y + 4)
                    close()
                }
                drawPath(tree, Color(0xFF102C39))
            }
            drawPath(path("M192 161H221L415 198V360H-15V201Z"),
                Brush.verticalGradient(listOf(Color(0xFF738490), Color(0xFF344958), Color(0xFF172734),
                    Color(0xFF101B26)), startY = 161f, endY = 330f))
            val paint = Color(0xFFA5B7BE)
            fill("M195 162L0 204V208Z M219 162L400 204V208Z", paint)
            fill("M194 161L0 189V195Z M222 161L400 189V195Z", Color(0xFF557183))
            line("M194 161L0 188 M222 161L400 188", Color(0xFFABC3CA), 1.2f)
            for (x in listOf(11f, 77f, 119f, 146f, 163f, 175f)) {
                val h = (190 - x) / 10
                drawLine(Color(0xFF142A35), Offset(x, 163 + .147f * (190 - x)), Offset(x, 167 + 2 * h), h / 5)
                drawLine(Color(0xFF142A35), Offset(400-x, 163 + .147f * (190 - x)), Offset(400-x, 167 + 2 * h), h / 5)
            }
            fill("M202 163L0 298V316Z M212 163L400 298V316Z", Color(0xFF9BAFB8))
            fill("M203 164L19 333H382L210 164Z", Color(0x1F55F5DA))
            val mint = Color(0xFF75ECD7)
            line("M203 165L28 331 M211 165L372 331", mint.copy(.18f), 6f)
            line("M203 165L28 331 M211 165L372 331", mint, 1.8f)
            fill("M152 201L136 213L132 213L149 201Z M112 231L78 257H70L107 231Z M245 200L261 213H265L248 200Z M286 231L320 257H328L291 231Z", Color(0xFFDAE6EB))
            // Ground shadow, wheel wells and the faceted body of the lead vehicle.
            drawOval(Color(0x99111923), Offset(118f, 259f), Size(164f, 16f))
            val black = Color(0xFF0A1521)
            fill("M136 225H264V265Q264 269 258 269H245Q241 269 241 265H159Q159 269 155 269H141Q136 269 136 265Z",black)
            fill("M146 217L130 215Q123 206 135 207L150 213M254 217L270 215Q277 206 265 207L250 213",black)
            drawPath(path("M135 226Q135 222 146 215L159 195Q162 190 174 189Q200 187 226 189Q238 190 241 195L254 215Q265 222 265 226L264 250L256 260H144L136 250Z"),
                Brush.verticalGradient(0f to Color.White, .31f to Color(0xFFADC2D0), .47f to Color(0xFFF6F4EA),
                    .53f to Color(0xFF77909E), .87f to Color(0xFF425763), 1f to black, startY=188f, endY=260f))
            drawPath(path("M151 215L163 195Q200 191 237 195L249 215Z"),
                Brush.verticalGradient(listOf(Color(0xFF455B70), black), startY=194f, endY=215f))
            fill("M153 213L163 195L205 193L187 210Z",Color(0x227E9AA9))
            fill("M135 225L169 229H231L265 225L262 236L238 239L226 235H174L162 239L138 236Z", black)
            val red = Color(0xFFFF574A)
            for (x in listOf(151f,249f)) {
                drawCircle(Brush.radialGradient(listOf(red.copy(.65f),Color.Transparent),Offset(x,232f),21f),21f,Offset(x,232f))
            }
            line("M139 229L163 233L173 231H227L237 233L261 229",red,3.6f)
            line("M139 229L163 233M237 233L261 229",Color(0xFFFFDFAC),1.4f)
            fill("M136 244L153 254H247L264 244L259 259H141Z",black)
            fill("M180 237H220L216 250H184Z",Color(0xFF2B404C))
            fill("M188 240H212V247H188Z",Color(0xFFA5B7BC))
            line("M144 246L158 250M242 250L256 246",Color(0xFFE44940),2f)
            line("M193 220H207",Color.White,1.6f)
            line("M137 181H116V200 M263 181H284V200 M116 256V275H137 M263 275H284V256",mint,2.6f)
            drawRect(Brush.verticalGradient(listOf(Color.Transparent,bg), startY=267f,endY=354f), size=Size(400f,360f))
            drawRect(Brush.horizontalGradient(0f to bg,.08f to Color.Transparent,.92f to Color.Transparent,1f to bg,endX=400f),
                size = Size(400f,360f))
        }
    }
}
