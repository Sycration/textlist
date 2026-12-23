package app.textlist

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val LocalTextScale = compositionLocalOf { 1f }

/** A length that grows with the text, for icons and buttons next to it. */
val Int.scaled: Dp @Composable get() = (this * LocalTextScale.current).dp

/** The font scale of the device is replaced by [scale]. */
@Composable
fun Theme(scale: Float, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    fun style(size: Int) = TextStyle(fontSize = (size * scale).sp, lineHeight = (size * scale * 1.35f).sp)
    val typography = Typography(
        headlineMedium = style(26), titleLarge = style(22), titleMedium = style(18),
        bodyLarge = style(18), bodyMedium = style(15), bodySmall = style(13),
        labelLarge = style(18), labelMedium = style(14), labelSmall = style(12),
    )
    CompositionLocalProvider(
        LocalTextScale provides scale,
        LocalDensity provides Density(LocalDensity.current.density, 1f),
    ) {
        MaterialTheme(colorScheme = colors, typography = typography) { Surface(content = content) }
    }
}
