package io.github.leaandroo.downloadany.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val PureBlack = Color(0xFF000000)
val SurfaceDark = Color(0xFF141414)
val CardDark = Color(0xFF121212)
val InputDark = Color(0xFF070707)
val BorderDark = Color(0xFF242424)
val PillWhite = Color(0xFFF2F2F2)
val OnPillWhite = Color(0xFF0A0A0A)
val TextPrimary = Color(0xFFF2F2F2)
val TextSecondary = Color(0xFFD4D4D4)
val TextMuted = Color(0xFF8A8A8A)

val AccentAmber = Color(0xFFF5B942)
val AccentViolet = Color(0xFFB084F5)
val AccentCoral = Color(0xFFE06C75)

val StatusGreen = Color(0xFF6EE7A8)
val StatusGreenBg = Color(0xFF0E1F16)
val StatusGreenBorder = Color(0xFF1D4D34)

val StatusRed = Color(0xFFFF8C97)
val StatusRedBg = Color(0xFF241013)
val StatusRedBorder = Color(0xFF5C2028)

val PlatformYouTube = Color(0xFFFF5C6C)
val PlatformTwitter = Color(0xFF4CB8FF)
val PlatformInstagram = Color(0xFFF472B6)

private val DownloadAnyDarkColorScheme = darkColorScheme(
    primary = PillWhite,
    onPrimary = OnPillWhite,
    primaryContainer = SurfaceDark,
    onPrimaryContainer = TextPrimary,
    secondary = AccentAmber,
    onSecondary = OnPillWhite,
    tertiary = AccentViolet,
    onTertiary = OnPillWhite,
    background = PureBlack,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = CardDark,
    onSurfaceVariant = TextMuted,
    outline = BorderDark,
    error = StatusRed,
    onError = OnPillWhite,
    errorContainer = StatusRedBg,
    onErrorContainer = StatusRed,
)

@Composable
fun DownloadAnyTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = DownloadAnyDarkColorScheme,
        content = content,
    )
}
