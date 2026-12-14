package com.example.adas.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Custom color palette for the ADAS system.
 * Exposes all semantic theme values for both Dark and Light modes.
 */
data class AdasColors(
    val background: Color,
    val surface: Color,
    val glass: Color,
    val glassStroke: Color,
    val cyan: Color,
    val pink: Color,
    val amber: Color,
    val green: Color,
    val purple: Color,
    val hudText: Color,
    val hudDim: Color,
    val textPrimary: Color,
    val danger: Color,
    val dangerDim: Color,
    val online: Color,
    val offline: Color
)

val DarkAdasColors = AdasColors(
    background = Color(0xFF0C131D), surface = Color(0xFF17212E),
    glass = Color(0xEC101923), glassStroke = Color(0xFF2A3848),
    cyan = Color(0xFF73E5D2), pink = Color(0xFFFFA58F),
    amber = Color(0xFFFFCC75), green = Color(0xFF80E7AA),
    purple = Color(0xFF98BEDC), hudText = Color(0xFFD5E0EB),
    hudDim = Color(0xFFA3B4C7), textPrimary = Color(0xFFF3F7FC),
    danger = Color(0xFFFF756E), dangerDim = Color(0x44FF756E),
    online = Color(0xFF73E5D2), offline = Color(0xFFFF9186)
)

val LightAdasColors = AdasColors(
    background = Color(0xFFF3F7FA), surface = Color.White,
    glass = Color(0xF2FFFFFF), glassStroke = Color(0xFFD6E0E7),
    cyan = Color(0xFF006D63), pink = Color(0xFFB33725),
    amber = Color(0xFF925400), green = Color(0xFF086637),
    purple = Color(0xFF325878), hudText = Color(0xFF2A4053),
    hudDim = Color(0xFF506477), textPrimary = Color(0xFF101F30),
    danger = Color(0xFFBA302C), dangerDim = Color(0x22BA302C),
    online = Color(0xFF006D63), offline = Color(0xFFB33725)
)

val LocalAdasColors = staticCompositionLocalOf { DarkAdasColors }
