package me.rerere.rikkahub.ui.theme.presets

import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.PresetTheme

/**
 * 清透冰青：冰白 / 深靛黑底色搭配清亮冷青蓝，轻盈通透。
 */
val FrostCyanThemePreset by lazy {
    PresetTheme(
        id = "frost_cyan",
        name = {
            Text(stringResource(id = R.string.theme_name_frost_cyan))
        },
        standardLight = lightScheme,
        standardDark = darkScheme,
    )
}

private val primaryLight = Color(0xFF0F6D8C)
private val onPrimaryLight = Color(0xFFFFFFFF)
private val primaryContainerLight = Color(0xFFE3F4FA)
private val onPrimaryContainerLight = Color(0xFF08495F)
private val secondaryLight = Color(0xFF46606C)
private val onSecondaryLight = Color(0xFFFFFFFF)
private val secondaryContainerLight = Color(0xFFE1EDF2)
private val onSecondaryContainerLight = Color(0xFF29404A)
private val tertiaryLight = Color(0xFF49638A)
private val onTertiaryLight = Color(0xFFFFFFFF)
private val tertiaryContainerLight = Color(0xFFE4ECF8)
private val onTertiaryContainerLight = Color(0xFF273E5F)
private val errorLight = Color(0xFFC63838)
private val onErrorLight = Color(0xFFFFFFFF)
private val errorContainerLight = Color(0xFFFCE7E7)
private val onErrorContainerLight = Color(0xFF8C1D1D)
private val backgroundLight = Color(0xFFF8FCFE)
private val onBackgroundLight = Color(0xFF121C22)
private val surfaceLight = Color(0xFFF8FCFE)
private val onSurfaceLight = Color(0xFF121C22)
private val surfaceVariantLight = Color(0xFFE5EFF4)
private val onSurfaceVariantLight = Color(0xFF4E606B)
private val outlineLight = Color(0xFF879AA5)
private val outlineVariantLight = Color(0xFFDAE7ED)
private val scrimLight = Color(0xFF000000)
private val inverseSurfaceLight = Color(0xFF232F36)
private val inverseOnSurfaceLight = Color(0xFFEEF6FA)
private val inversePrimaryLight = Color(0xFF7FD1EA)
private val surfaceDimLight = Color(0xFFE0EAEE)
private val surfaceBrightLight = Color(0xFFF8FCFE)
private val surfaceContainerLowestLight = Color(0xFFFFFFFF)
private val surfaceContainerLowLight = Color(0xFFEFF6F9)
private val surfaceContainerLight = Color(0xFFE9F2F6)
private val surfaceContainerHighLight = Color(0xFFE2ECF1)
private val surfaceContainerHighestLight = Color(0xFFDAE6EC)

private val primaryDark = Color(0xFF7FD1EA)
private val onPrimaryDark = Color(0xFF063242)
private val primaryContainerDark = Color(0xFF134456)
private val onPrimaryContainerDark = Color(0xFFD4F0F9)
private val secondaryDark = Color(0xFFACC6D2)
private val onSecondaryDark = Color(0xFF19303A)
private val secondaryContainerDark = Color(0xFF27404B)
private val onSecondaryContainerDark = Color(0xFFD7E8F0)
private val tertiaryDark = Color(0xFFA3BCE0)
private val onTertiaryDark = Color(0xFF19304F)
private val tertiaryContainerDark = Color(0xFF2B4366)
private val onTertiaryContainerDark = Color(0xFFDCE8FA)
private val errorDark = Color(0xFFF49A9A)
private val onErrorDark = Color(0xFF5C1111)
private val errorContainerDark = Color(0xFF7D2020)
private val onErrorContainerDark = Color(0xFFFCE4E4)
private val backgroundDark = Color(0xFF0C1317)
private val onBackgroundDark = Color(0xFFE2ECF0)
private val surfaceDark = Color(0xFF0C1317)
private val onSurfaceDark = Color(0xFFE2ECF0)
private val surfaceVariantDark = Color(0xFF202E36)
private val onSurfaceVariantDark = Color(0xFF96ABB6)
private val outlineDark = Color(0xFF475C68)
private val outlineVariantDark = Color(0xFF24333C)
private val scrimDark = Color(0xFF000000)
private val inverseSurfaceDark = Color(0xFFE2ECF0)
private val inverseOnSurfaceDark = Color(0xFF1F2B32)
private val inversePrimaryDark = Color(0xFF0F6D8C)
private val surfaceDimDark = Color(0xFF0C1317)
private val surfaceBrightDark = Color(0xFF2C3B44)
private val surfaceContainerLowestDark = Color(0xFF080D10)
private val surfaceContainerLowDark = Color(0xFF141E24)
private val surfaceContainerDark = Color(0xFF19242B)
private val surfaceContainerHighDark = Color(0xFF202D35)
private val surfaceContainerHighestDark = Color(0xFF283740)

private val lightScheme = lightColorScheme(
    primary = primaryLight,
    onPrimary = onPrimaryLight,
    primaryContainer = primaryContainerLight,
    onPrimaryContainer = onPrimaryContainerLight,
    secondary = secondaryLight,
    onSecondary = onSecondaryLight,
    secondaryContainer = secondaryContainerLight,
    onSecondaryContainer = onSecondaryContainerLight,
    tertiary = tertiaryLight,
    onTertiary = onTertiaryLight,
    tertiaryContainer = tertiaryContainerLight,
    onTertiaryContainer = onTertiaryContainerLight,
    error = errorLight,
    onError = onErrorLight,
    errorContainer = errorContainerLight,
    onErrorContainer = onErrorContainerLight,
    background = backgroundLight,
    onBackground = onBackgroundLight,
    surface = surfaceLight,
    onSurface = onSurfaceLight,
    surfaceVariant = surfaceVariantLight,
    onSurfaceVariant = onSurfaceVariantLight,
    outline = outlineLight,
    outlineVariant = outlineVariantLight,
    scrim = scrimLight,
    inverseSurface = inverseSurfaceLight,
    inverseOnSurface = inverseOnSurfaceLight,
    inversePrimary = inversePrimaryLight,
    surfaceDim = surfaceDimLight,
    surfaceBright = surfaceBrightLight,
    surfaceContainerLowest = surfaceContainerLowestLight,
    surfaceContainerLow = surfaceContainerLowLight,
    surfaceContainer = surfaceContainerLight,
    surfaceContainerHigh = surfaceContainerHighLight,
    surfaceContainerHighest = surfaceContainerHighestLight,
)

private val darkScheme = darkColorScheme(
    primary = primaryDark,
    onPrimary = onPrimaryDark,
    primaryContainer = primaryContainerDark,
    onPrimaryContainer = onPrimaryContainerDark,
    secondary = secondaryDark,
    onSecondary = onSecondaryDark,
    secondaryContainer = secondaryContainerDark,
    onSecondaryContainer = onSecondaryContainerDark,
    tertiary = tertiaryDark,
    onTertiary = onTertiaryDark,
    tertiaryContainer = tertiaryContainerDark,
    onTertiaryContainer = onTertiaryContainerDark,
    error = errorDark,
    onError = onErrorDark,
    errorContainer = errorContainerDark,
    onErrorContainer = onErrorContainerDark,
    background = backgroundDark,
    onBackground = onBackgroundDark,
    surface = surfaceDark,
    onSurface = onSurfaceDark,
    surfaceVariant = surfaceVariantDark,
    onSurfaceVariant = onSurfaceVariantDark,
    outline = outlineDark,
    outlineVariant = outlineVariantDark,
    scrim = scrimDark,
    inverseSurface = inverseSurfaceDark,
    inverseOnSurface = inverseOnSurfaceDark,
    inversePrimary = inversePrimaryDark,
    surfaceDim = surfaceDimDark,
    surfaceBright = surfaceBrightDark,
    surfaceContainerLowest = surfaceContainerLowestDark,
    surfaceContainerLow = surfaceContainerLowDark,
    surfaceContainer = surfaceContainerDark,
    surfaceContainerHigh = surfaceContainerHighDark,
    surfaceContainerHighest = surfaceContainerHighestDark,
)
