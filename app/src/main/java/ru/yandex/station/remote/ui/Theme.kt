package ru.yandex.station.remote.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Основная OLED-палитра
val OledBlack = Color(0xFF000000)
val DarkSurface = Color(0xFF141418)
val DarkSurfaceElevated = Color(0xFF1E1E24)
val DarkSurfaceGlass = Color(0xEB141418)
val DarkBorder = Color(0xFF2B2B33)
val DarkDivider = Color(0xFF222228)

// Акценты
val AccentYandex = Color(0xFFFFCC00)
val AccentYandexSoft = Color(0x24FFCC00)
val AccentRed = Color(0xFFFF3B54)
val AccentRedSoft = Color(0x24FF3B54)
val AccentBlue = Color(0xFF4C8DFF)
val AccentBlueSoft = Color(0x244C8DFF)

// Текст и статусы
val TextPrimary = Color(0xFFF2F2F5)
val TextSecondary = Color(0xFF9B9BA6)
val StatusGreen = Color(0xFF34C759)
val StatusGreenSoft = Color(0x2434C759)
val StatusRed = Color(0xFFFF453A)

private val DarkColorScheme = darkColorScheme(
    primary = AccentYandex,
    onPrimary = Color.Black,
    secondary = AccentBlue,
    onSecondary = Color.White,
    background = OledBlack,
    onBackground = TextPrimary,
    surface = DarkSurface,
    onSurface = TextPrimary,
    surfaceVariant = DarkSurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = DarkBorder
)

private val AppTypography = Typography(
    titleLarge = TextStyle(
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp,
        color = TextPrimary
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        color = TextPrimary
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        color = TextPrimary
    ),
    bodyMedium = TextStyle(
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 18.sp,
        color = TextPrimary
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 16.sp,
        color = TextSecondary
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.1.sp
    ),
    labelMedium = TextStyle(
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold
    ),
    labelSmall = TextStyle(
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium
    )
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun YandexRemoteTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        typography = AppTypography,
        shapes = AppShapes,
        content = content
    )
}
