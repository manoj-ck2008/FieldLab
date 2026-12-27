package dev.fieldlab.probe.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object LabPalette {
    val DeepSlate = Color(0xFF16323B)
    val TealMeasured = Color(0xFF1E6B7B)
    val TealSoft = Color(0xFF5FA7B5)
    val BrassReference = Color(0xFFB67215)
    val BrassSoft = Color(0xFFE5AF58)
    val ClayRetake = Color(0xFF8F4A2F)
    val ClaySoft = Color(0xFFD98B6C)
    val PaperBg = Color(0xFFF6F5F1)
    val PaperCard = Color(0xFFFFFFFF)
    val PaperLine = Color(0xFFD7DCE0)
    val NightBg = Color(0xFF0E171B)
    val NightCard = Color(0xFF17242A)
    val NightLine = Color(0xFF2D3F47)
}

private val LightColors = lightColorScheme(
    primary = LabPalette.TealMeasured,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6ECEF),
    onPrimaryContainer = LabPalette.DeepSlate,
    secondary = LabPalette.BrassReference,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF6E7CC),
    onSecondaryContainer = Color(0xFF422802),
    tertiary = LabPalette.ClayRetake,
    onTertiary = Color.White,
    background = LabPalette.PaperBg,
    onBackground = Color(0xFF142329),
    surface = LabPalette.PaperCard,
    onSurface = Color(0xFF142329),
    surfaceVariant = Color(0xFFECEFE9),
    onSurfaceVariant = Color(0xFF415258),
    outline = LabPalette.PaperLine
)

private val DarkColors = darkColorScheme(
    primary = LabPalette.TealSoft,
    onPrimary = Color(0xFF092228),
    primaryContainer = Color(0xFF1B454F),
    onPrimaryContainer = Color(0xFFD2ECF1),
    secondary = LabPalette.BrassSoft,
    onSecondary = Color(0xFF3A2300),
    secondaryContainer = Color(0xFF593808),
    onSecondaryContainer = Color(0xFFF8E5C3),
    tertiary = LabPalette.ClaySoft,
    onTertiary = Color(0xFF3B1506),
    background = LabPalette.NightBg,
    onBackground = Color(0xFFE5ECEF),
    surface = LabPalette.NightCard,
    onSurface = Color(0xFFE5ECEF),
    surfaceVariant = Color(0xFF213138),
    onSurfaceVariant = Color(0xFFB3C3C9),
    outline = LabPalette.NightLine
)

@Composable
fun FieldLabTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
