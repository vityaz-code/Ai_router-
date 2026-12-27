package dev.aihub.mobile.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Тёплая бумага, один терракотовый акцент, заголовки с засечками. */
private val Light = lightColorScheme(
    primary = Color(0xFFB5532F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF3DFD6),
    onPrimaryContainer = Color(0xFF5E2410),
    secondary = Color(0xFF55534B),
    secondaryContainer = Color(0xFFEBE7DB),
    onSecondaryContainer = Color(0xFF2B2A27),
    background = Color(0xFFFAF9F5),
    onBackground = Color(0xFF1F1E1B),
    surface = Color(0xFFFAF9F5),
    onSurface = Color(0xFF1F1E1B),
    onSurfaceVariant = Color(0xFF66645C),
    surfaceVariant = Color(0xFFF0EEE6),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF4F2EA),
    surfaceContainerHigh = Color(0xFFF0EEE6),
    surfaceContainerHighest = Color(0xFFEBE7DB),
    outline = Color(0xFF8A877C),
    outlineVariant = Color(0xFFDFDBCE),
    error = Color(0xFFA32D2D),
    errorContainer = Color(0xFFF8E1DE),
    onErrorContainer = Color(0xFF6B1A1A),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFE08A68),
    onPrimary = Color(0xFF331206),
    primaryContainer = Color(0xFF5B2C1B),
    onPrimaryContainer = Color(0xFFF7DDD2),
    secondary = Color(0xFFD5D2C7),
    secondaryContainer = Color(0xFF3D3B36),
    onSecondaryContainer = Color(0xFFEDEBE3),
    background = Color(0xFF21201D),
    onBackground = Color(0xFFEDEBE3),
    surface = Color(0xFF21201D),
    onSurface = Color(0xFFEDEBE3),
    onSurfaceVariant = Color(0xFFB3B0A5),
    surfaceVariant = Color(0xFF33312D),
    surfaceContainerLowest = Color(0xFF1A1917),
    surfaceContainerLow = Color(0xFF2B2A26),
    surfaceContainer = Color(0xFF292824),
    surfaceContainerHigh = Color(0xFF33312D),
    surfaceContainerHighest = Color(0xFF3D3B36),
    outline = Color(0xFF8A877C),
    outlineVariant = Color(0xFF45433D),
    error = Color(0xFFF0A09A),
    errorContainer = Color(0xFF5A2522),
    onErrorContainer = Color(0xFFFADAD6),
)

private val Type = Typography().run {
    fun TextStyle.serif() = copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium)
    copy(
        headlineMedium = headlineMedium.serif().copy(fontSize = 28.sp),
        titleLarge = titleLarge.serif(),
        titleMedium = titleMedium.serif().copy(fontSize = 18.sp),
        bodyLarge = bodyLarge.copy(letterSpacing = 0.sp),
    )
}

@Composable
fun HubTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (isSystemInDarkTheme()) Dark else Light,
    typography = Type,
    shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(22.dp)),
    content = content,
)
