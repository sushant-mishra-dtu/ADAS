package com.example.adas

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.adas.theme.AdasColors

/**
 * Transparent Compose [Canvas] overlay drawn on top of the camera feed.
 * Fully supports dynamic Light/Dark theme configurations.
 */
@Composable
fun DetectionOverlay(
    detections: List<Detection>,
    viewModel: AdasViewModel,
    modifier: Modifier = Modifier
) {
    val colors = com.example.adas.theme.DarkAdasColors
    val textMeasurer = rememberTextMeasurer()
    val frameAspect by viewModel.frameAspect.collectAsState()
    val faceBoxes by viewModel.faceBoxes.collectAsState()

    Canvas(modifier = modifier.fillMaxSize()) {
        // ── Compute the FIT_CENTER content rect for the camera frame ───────────
        // Falls back to the full view if the frame aspect isn't known yet.
        val content: Rect = if (frameAspect <= 0f) {
            Rect(0f, 0f, size.width, size.height)
        } else {
            val viewAspect = size.width / size.height
            if (frameAspect > viewAspect) {
                // Frame wider than view → letterbox top/bottom
                val ch = size.width / frameAspect
                val oy = (size.height - ch) / 2f
                Rect(0f, oy, size.width, oy + ch)
            } else {
                // Frame taller than view → pillarbox left/right
                val cw = size.height * frameAspect
                val ox = (size.width - cw) / 2f
                Rect(ox, 0f, ox + cw, size.height)
            }
        }

        // ── Detections ─────────────────────────────────────────────────────────
        detections.forEach { detection ->
            drawDetection(detection, content, textMeasurer, colors)
        }

        // ── PII face redaction (on-device) ─────────────────────────────────────
        // Best-effort masks from the latest analyzed frame.
        faceBoxes.forEach { box ->
            drawFaceRedaction(box, content, textMeasurer)
        }
    }
}

/** Cover a detected face with an opaque, pixelated redaction box + "PII" tag. */
private fun DrawScope.drawFaceRedaction(
    box: RectF,
    content: Rect,
    textMeasurer: TextMeasurer
) {
    val left   = content.left + box.left   * content.width
    val top    = content.top  + box.top    * content.height
    val right  = content.left + box.right  * content.width
    val bottom = content.top  + box.bottom * content.height
    val w = right - left
    val h = bottom - top
    if (w <= 0f || h <= 0f) return

    // Opaque base so nothing shows through.
    drawRect(color = Color.Black, topLeft = Offset(left, top), size = Size(w, h))

    // Mosaic/pixelation hint.
    val cell = (minOf(w, h) / 6f).coerceAtLeast(6f)
    var y = top; var row = 0
    while (y < bottom) {
        var x = left; var col = 0
        while (x < right) {
            val a = if ((row + col) % 2 == 0) 0.10f else 0.22f
            drawRect(
                color = Color.White.copy(alpha = a),
                topLeft = Offset(x, y),
                size = Size(minOf(cell, right - x), minOf(cell, bottom - y))
            )
            x += cell; col++
        }
        y += cell; row++
    }

    // Border + tag.
    drawRect(
        color = Color.White.copy(alpha = 0.5f),
        topLeft = Offset(left, top),
        size = Size(w, h),
        style = Stroke(width = 1.5.dp.toPx())
    )
    val style = TextStyle(
        color = Color.White,
        fontSize = 8.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.SansSerif
    )
    drawText(
        textMeasurer = textMeasurer,
        text = "PII",
        style = style,
        topLeft = Offset(left + 3.dp.toPx(), top + 3.dp.toPx())
    )
}

private fun DrawScope.drawDetection(
    detection: Detection,
    content: Rect,
    textMeasurer: TextMeasurer,
    colors: AdasColors
) {
    val box   = detection.boundingBox
    val color = when (detection.label) {
        // Vulnerable / unpredictable road users — highest priority (pink)
        "person", "rider", "bicycle", "animal" -> colors.pink
        // Smaller vehicles (amber)
        "motorcycle", "car", "autorickshaw"    -> colors.amber
        // Large vehicles (cyan)
        "truck", "bus", "vehicle_fallback"     -> colors.cyan
        // Informational (green)
        "traffic_sign", "traffic_light"        -> colors.green
        else                                   -> colors.textPrimary
    }

    // Map normalized [0,1] coords into the letterboxed content rect
    val left   = content.left + box.left   * content.width
    val top    = content.top  + box.top    * content.height
    val right  = content.left + box.right  * content.width
    val bottom = content.top  + box.bottom * content.height
    val w = right - left
    val h = bottom - top

    // ── Box fill (very subtle, adds depth) ────────────────────────────────────
    drawRect(
        color = color.copy(alpha = 0.06f),
        topLeft = Offset(left, top),
        size = Size(w, h)
    )

    // ── Bounding box stroke ────────────────────────────────────────────────────
    drawRect(
        color = color.copy(alpha = 0.7f),
        topLeft = Offset(left, top),
        size = Size(w, h),
        style = Stroke(width = 1.5.dp.toPx())
    )

    // ── Corner accent marks (L-shaped brackets) ───────────────────────────────
    val cornerLen = minOf(w, h) * 0.20f
    val cornerStroke = 3.dp.toPx()

    // top-left
    drawLine(color, Offset(left, top + cornerLen), Offset(left, top), cornerStroke)
    drawLine(color, Offset(left, top), Offset(left + cornerLen, top), cornerStroke)
    // top-right
    drawLine(color, Offset(right - cornerLen, top), Offset(right, top), cornerStroke)
    drawLine(color, Offset(right, top), Offset(right, top + cornerLen), cornerStroke)
    // bottom-left
    drawLine(color, Offset(left, bottom - cornerLen), Offset(left, bottom), cornerStroke)
    drawLine(color, Offset(left, bottom), Offset(left + cornerLen, bottom), cornerStroke)
    // bottom-right
    drawLine(color, Offset(right - cornerLen, bottom), Offset(right, bottom), cornerStroke)
    drawLine(color, Offset(right, bottom), Offset(right, bottom - cornerLen), cornerStroke)

    // ── Label badge ────────────────────────────────────────────────────────────
    val confText  = "%.0f%%".format(detection.confidence * 100f)
    val labelLine = "${detection.label.uppercase()}  $confText"

    val labelStyle = TextStyle(
        color      = colors.background,
        fontSize   = 12.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.SansSerif
    )
    val measuredLabel = textMeasurer.measure(labelLine, labelStyle)
    val pad = 4.dp.toPx()
    val badgeW = measuredLabel.size.width + pad * 2
    val badgeH = measuredLabel.size.height + pad * 2
    val badgeLeft = left.coerceIn(0f, (size.width - badgeW).coerceAtLeast(0f))
    val badgeTop = (top - badgeH).coerceAtLeast(0f)

    // Badge background
    drawRect(
        color   = color,
        topLeft = Offset(badgeLeft, badgeTop),
        size    = Size(badgeW, badgeH)
    )

    // Class + confidence text
    drawText(
        textMeasurer = textMeasurer,
        text  = labelLine,
        style = labelStyle,
        topLeft = Offset(badgeLeft + pad, badgeTop + pad)
    )
}
