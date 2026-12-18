package com.example.adas

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.PathParser
import com.example.adas.theme.AdasTheme

internal enum class Symbol(val data: String, val solid: Boolean = false) {
    Road("M1 21L9 3H12L7 21Z M17 21L13 3H16L23 21Z M11 15H13L13.5 21H10.5Z M11.6 8H12.4L12.8 12H11.2Z", true),
    Back("M20 12H4M11 5L4 12L11 19"),
    Next("M4 12H20M13 5L20 12L13 19"),
    Chevron("M9 5L16 12L9 19"),
    Close("M5 5L19 19M19 5L5 19"),
    Info("M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2M12 11V16M12 7.6V7.7"),
    Settings("M3 6H6M10 6H21M3 12H14M18 12H21M3 18H8M12 18H21M6 6a2 2 0 1 0 4 0a2 2 0 1 0 -4 0M14 12a2 2 0 1 0 4 0a2 2 0 1 0 -4 0M8 18a2 2 0 1 0 4 0a2 2 0 1 0 -4 0"),
    Clips("M6 3H18M4 7H20M4 10H20Q22 10 22 12V20Q22 22 20 22H4Q2 22 2 20V12Q2 10 4 10ZM10.5 13.5L14.5 16L10.5 18.5Z"),
    Camera("M3 6H7L9 3H15L17 6H21Q22 6 22 8V18Q22 20 20 20H4Q2 20 2 18V8Q2 6 3 6ZM8 13a4 4 0 1 0 8 0a4 4 0 1 0 -8 0"),
    Pin("M12 22C10 19 4 14 4 10A8 8 0 0 1 20 10C20 14 14 19 12 22ZM9 10a3 3 0 1 0 6 0a3 3 0 1 0 -6 0"),
    Record("M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2M12 7A5 5 0 1 0 12 17A5 5 0 1 0 12 7"),
    Stop("M5 5H19V19H5Z",true),
    Play("M6 3L21 12L6 21Z",true),
    Pause("M5 4H10V20H5ZM14 4H19V20H14Z",true),
    First("M6 5V19M19 5L9 12L19 19Z"),
    Prev("M6 6V18M18 6L10 12L18 18"),
    Forward("M18 6V18M6 6L14 12L6 18"),
    Last("M18 5V19M5 5L15 12L5 19Z"),
    Refresh("M21 5V11H15M20.5 11A8.5 8.5 0 1 0 20 16"),
    Warn("M10.4 4Q12 1 13.6 4L22 19Q23 21 20 21H4Q1 21 2 19ZM12 9V13M12 17V17.1"),
    Upload("M12 16V3M6 9L12 3L18 9M3 16V21H21V16"),
    Privacy("M6 10V7A6 6 0 0 1 18 7V10M5 10H19Q21 10 21 12V20Q21 22 19 22H5Q3 22 3 20V12Q3 10 5 10ZM12 15V17")
}

@Composable
internal fun Glyph(symbol: Symbol, tint: Color, modifier: Modifier = Modifier.size(23.dp)) {
    val path = remember(symbol) { PathParser.createPathFromPathData(symbol.data).asComposePath() }
    Canvas(modifier) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            if (symbol.solid) drawPath(path, tint)
            else drawPath(path, tint, style = Stroke(1.85f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun RoundAction(symbol: Symbol, label: String, onClick: () -> Unit) {
    val c = AdasTheme.colors
    IconButton(onClick, Modifier.size(48.dp).semantics { contentDescription = label }) {
        Box(Modifier.size(42.dp).background(c.surface, CircleShape), contentAlignment = Alignment.Center) {
            Glyph(symbol, c.textPrimary, Modifier.size(21.dp))
        }
    }
}

@Composable
internal fun PrimaryAction(label: String, onClick: () -> Unit) {
    val c = AdasTheme.colors
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 62.dp), shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(containerColor = c.cyan, contentColor = c.background),
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 14.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Glyph(Symbol.Next, c.background)
    }
}

@Composable
internal fun Wordmark() {
    val c = AdasTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Glyph(Symbol.Road, c.cyan, Modifier.size(32.dp))
        Text("ADAS", color = c.textPrimary, fontWeight = FontWeight.Black, fontSize = 23.sp,
            letterSpacing = 1.4.sp)
    }
}
