package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

data class CipherBeamExtendedColors(
    val verified: Color,
    val verifiedContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val cardBorder: Color,
    val cardBorderActive: Color,
    val heroScrimStart: Color,
    val heroScrimEnd: Color
)

private val DarkExtendedColors = CipherBeamExtendedColors(
    verified = EmeraldSecondary,
    verifiedContainer = EmeraldContainer,
    warning = AmberTertiary,
    warningContainer = AmberContainer,
    cardBorder = SlateOutlineSubtle,
    cardBorderActive = CyanPrimary.copy(alpha = 0.55f),
    heroScrimStart = SlateBackground.copy(alpha = 0.94f),
    heroScrimEnd = SlateBackground.copy(alpha = 0.55f)
)

private val LightExtendedColors = CipherBeamExtendedColors(
    verified = EmeraldSecondaryLight,
    verifiedContainer = EmeraldContainerLight,
    warning = AmberTertiaryLight,
    warningContainer = AmberContainerLight,
    cardBorder = LightOutlineSubtle,
    cardBorderActive = CyanPrimaryLight.copy(alpha = 0.55f),
    heroScrimStart = Color(0xFF0A1624).copy(alpha = 0.92f),
    heroScrimEnd = Color(0xFF0A1624).copy(alpha = 0.52f)
)

val LocalCipherBeamColors = staticCompositionLocalOf { DarkExtendedColors }

private val DarkColorScheme = darkColorScheme(
    primary = CyanPrimary,
    onPrimary = CyanOnPrimary,
    primaryContainer = CyanContainer,
    onPrimaryContainer = CyanOnContainer,
    secondary = EmeraldSecondary,
    onSecondary = EmeraldOnSecondary,
    secondaryContainer = EmeraldContainer,
    onSecondaryContainer = EmeraldOnContainer,
    tertiary = AmberTertiary,
    onTertiary = AmberOnTertiary,
    tertiaryContainer = AmberContainer,
    onTertiaryContainer = AmberOnContainer,
    background = SlateBackground,
    onBackground = TextLightPrimary,
    surface = SlateSurface,
    onSurface = TextLightPrimary,
    surfaceVariant = SlateSurfaceVariant,
    onSurfaceVariant = TextLightSecondary,
    surfaceContainerHigh = SlateSurfaceHigh,
    outline = SlateOutline,
    outlineVariant = SlateOutlineSubtle,
    error = ErrorRose,
    onError = ErrorOnRose,
    errorContainer = ErrorContainer,
    onErrorContainer = ErrorOnContainer
)

private val LightColorScheme = lightColorScheme(
    primary = CyanPrimaryLight,
    onPrimary = Color.White,
    primaryContainer = CyanContainerLight,
    onPrimaryContainer = CyanOnContainerLight,
    secondary = EmeraldSecondaryLight,
    onSecondary = Color.White,
    secondaryContainer = EmeraldContainerLight,
    onSecondaryContainer = EmeraldOnContainerLight,
    tertiary = AmberTertiaryLight,
    onTertiary = Color.White,
    tertiaryContainer = AmberContainerLight,
    onTertiaryContainer = AmberOnContainerLight,
    background = LightBackground,
    onBackground = TextDarkPrimary,
    surface = LightSurface,
    onSurface = TextDarkPrimary,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = TextDarkSecondary,
    surfaceContainerHigh = LightSurfaceHigh,
    outline = LightOutline,
    outlineVariant = LightOutlineSubtle,
    error = ErrorRoseLight,
    onError = Color.White,
    errorContainer = ErrorContainerLight,
    onErrorContainer = ErrorOnContainerLight
)

val CipherBeamShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun CipherBeamTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val extended = if (darkTheme) DarkExtendedColors else LightExtendedColors

    CompositionLocalProvider(LocalCipherBeamColors provides extended) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = CipherBeamTypography,
            shapes = CipherBeamShapes,
            content = content
        )
    }
}
