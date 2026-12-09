package com.sarotech.refocus.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val PureBlack = Color(0xFF000000)
val GlassDark = Color(0xE6121216)
val GoldAccent = Color(0xFFD4AF37)
val BurgundyAccent = Color(0xFF800020)
val MutedGrey = Color(0xFF8E8E93)

private val RefocusDarkColors = darkColorScheme(
    primary = GoldAccent,
    secondary = BurgundyAccent,
    background = PureBlack,
    surface = GlassDark,
    onPrimary = PureBlack,
    onBackground = Color.White,
    onSurface = Color.White
)

@Composable
fun RefocusTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = RefocusDarkColors, content = content)
}
