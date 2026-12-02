package me.rerere.rikkahub.ui.theme.presets

import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.PresetTheme

/**
 * 冰川雾蓝：纯净冷白 / 深邃冷炭底色，低饱和石板蓝主色与冷青点缀，克制耐看。
 */
val GlacierSlateThemePreset by lazy {
    PresetTheme(
        id = "glacier_slate",
        name = {
            Text(stringResource(id = R.string.theme_name_glacier_slate))
        },
        standardLight = lightScheme,
        standardDark = darkScheme,
    )
}

private val primaryLight = Color(0xFF2B4C7E)
private val onPrimaryLight = Color(0xFFFFFFFF)
private val primaryContainerLight = Color(0xFFE6EEF8)
private val onPrimaryContainerLight = Color(0xFF1B355C)
private val secondaryLight = Color(0xFF4D5D73)
private val onSecondaryLight = Color(0xFFFFFFFF)
private val secondaryContainerLight = Color(0xFFE3EAF2)
private val onSecondaryContainerLight = Color(0xFF2E3D52)
private val tertiaryLight = Color(0xFF3B6E75)
private val onTertiaryLight = Color(0xFFFFFFFF)
private val tertiaryContainerLight = Color(0xFFDCEEEF)
private val onTertiaryContainerLight = Color(0xFF1E494F)
private val errorLight = Color(0xFFC63838)
private val onErrorLight = Color(0xFFFFFFFF)
private val errorContainerLight = Color(0xFFFCE7E7)
private val onErrorContainerLight = Color(0xFF8C1D1D)
private val backgroundLight = Color(0xFFF9FBFD)
private val onBackgroundLight = Color(0xFF141B24)
private val surfaceLight = Color(0xFFF9FBFD)
private val onSurfaceLight = Color(0xFF141B24)
private val surfaceVariantLight = Color(0xFFE8EEF5)
private val onSurfaceVariantLight = Color(0xFF536070)
private val outlineLight = Color(0xFF8C9AAD)
private val outlineVariantLight = Color(0xFFDFE6EE)
private val scrimLight = Color(0xFF000000)
private val inverseSurfaceLight = Color(0xFF252E3A)
private val inverseOnSurfaceLight = Color(0xFFF1F5FA)
private val inversePrimaryLight = Color(0xFF9BBCE8)
private val surfaceDimLight = Color(0xFFE3E9F0)
private val surfaceBrightLight = Color(0xFFF9FBFD)
private val surfaceContainerLowestLight = Color(0xFFFFFFFF)
private val surfaceContainerLowLight = Color(0xFFF1F5F9)
private val surfaceContainerLight = Color(0xFFECF1F7)
private val surfaceContainerHighLight = Color(0xFFE5ECF4)
private val surfaceContainerHighestLight = Color(0xFFDDE5EF)

private val primaryDark = Color(0xFF9BBCE8)
private val onPrimaryDark = Color(0xFF0E274A)
private val primaryContainerDark = Color(0xFF1E3557)
private val onPrimaryContainerDark = Color(0xFFDCE9FA)
private val secondaryDark = Color(0xFFB3C2D6)
private val onSecondaryDark = Color(0xFF1E2B3D)
private val secondaryContainerDark = Color(0xFF2B394D)
private val onSecondaryContainerDark = Color(0xFFDCE5F2)
private val tertiaryDark = Color(0xFF8EC6CD)
private val onTertiaryDark = Color(0xFF0E3439)
private val tertiaryContainerDark = Color(0xFF204B51)
private val onTertiaryContainerDark = Color(0xFFCFEFF2)
private val errorDark = Color(0xFFF49A9A)
private val onErrorDark = Color(0xFF5C1111)
private val errorContainerDark = Color(0xFF7D2020)
private val onErrorContainerDark = Color(0xFFFCE4E4)
private val backgroundDark = Color(0xFF0D1117)
private val onBackgroundDark = Color(0xFFE4EAF1)
private val surfaceDark = Color(0xFF0D1117)
private val onSurfaceDark = Color(0xFFE4EAF1)
private val surfaceVariantDark = Color(0xFF232C37)
private val onSurfaceVariantDark = Color(0xFF9AA8B8)
private val outlineDark = Color(0xFF4B5A6B)
private val outlineVariantDark = Color(0xFF26303D)
private val scrimDark = Color(0xFF000000)
private val inverseSurfaceDark = Color(0xFFE4EAF1)
private val inverseOnSurfaceDark = Color(0xFF222A35)
private val inversePrimaryDark = Color(0xFF2B4C7E)
private val surfaceDimDark = Color(0xFF0D1117)
private val surfaceBrightDark = Color(0xFF2F3946)
private val surfaceContainerLowestDark = Color(0xFF090C10)
private val surfaceContainerLowDark = Color(0xFF161C24)
private val surfaceContainerDark = Color(0xFF1B222C)
private val surfaceContainerHighDark = Color(0xFF232B36)
private val surfaceContainerHighestDark = Color(0xFF2B3542)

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
