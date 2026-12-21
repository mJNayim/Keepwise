package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CheckboxColors
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButtonColors
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.SelectableChipColors
import androidx.compose.material3.Shapes
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils

@Immutable
data class KeepwiseSemanticColors(
    val warrantyActive: Color,
    val warrantyActiveContainer: Color,
    val warrantyExpiring: Color,
    val warrantyExpiringContainer: Color,
    val warrantyExpired: Color,
    val warrantyExpiredContainer: Color,
    val warrantyNone: Color,
    val warrantyNoneContainer: Color,
    val expiryExpired: Color = ExpiryExpired,
    val expiryExpiredContainer: Color = ExpiryExpiredContainer,
    val expiryToday: Color = ExpiryToday,
    val expiryTodayContainer: Color = ExpiryTodayContainer,
    val expiryTomorrow: Color = ExpiryTomorrow,
    val expiryTomorrowContainer: Color = ExpiryTomorrowContainer,
    val expiryExpiringSoon: Color = ExpiryExpiringSoon,
    val expiryExpiringSoonContainer: Color = ExpiryExpiringSoonContainer,
    val expirySafe: Color = ExpirySafe,
    val expirySafeContainer: Color = ExpirySafeContainer,
    val heroStart: Color,
    val heroMid: Color,
    val heroEnd: Color,
    val accentTeal: Color,
    val destructive: Color = KeepwiseDestructiveLight,
    val destructiveContainer: Color = KeepwiseDestructiveContainerLight,
    val destructiveBorder: Color = KeepwiseDestructiveLight.copy(alpha = 0.55f),
    val interactiveAccent: Color = KeepwisePhthaloGreen
)

private val LightKeepwiseSemanticColors = KeepwiseSemanticColors(
    warrantyActive = WarrantyActiveLight,
    warrantyActiveContainer = WarrantyActiveContainerLight,
    warrantyExpiring = WarrantyExpiringLight,
    warrantyExpiringContainer = WarrantyExpiringContainerLight,
    warrantyExpired = WarrantyExpiredLight,
    warrantyExpiredContainer = WarrantyExpiredContainerLight,
    warrantyNone = WarrantyNoneLight,
    warrantyNoneContainer = WarrantyNoneContainerLight,
    heroStart = KeepwiseHeroStart,
    heroMid = KeepwiseHeroMid,
    heroEnd = KeepwiseHeroEnd,
    accentTeal = KeepwiseAccentTeal,
    destructive = KeepwiseDestructiveLight,
    destructiveContainer = KeepwiseDestructiveContainerLight,
    destructiveBorder = KeepwiseDestructiveLight.copy(alpha = 0.55f),
    interactiveAccent = KeepwisePhthaloGreen
)

private val DarkKeepwiseSemanticColors = KeepwiseSemanticColors(
    warrantyActive = WarrantyActiveDark,
    warrantyActiveContainer = WarrantyActiveContainerDark,
    warrantyExpiring = WarrantyExpiringDark,
    warrantyExpiringContainer = WarrantyExpiringContainerDark,
    warrantyExpired = WarrantyExpiredDark,
    warrantyExpiredContainer = WarrantyExpiredContainerDark,
    warrantyNone = WarrantyNoneDark,
    warrantyNoneContainer = WarrantyNoneContainerDark,
    heroStart = KeepwiseHeroStart,
    heroMid = KeepwiseHeroMid,
    heroEnd = KeepwiseHeroEnd,
    accentTeal = KeepwiseAccentTeal,
    destructive = KeepwiseDestructiveDark,
    destructiveContainer = KeepwiseDestructiveContainerDark,
    destructiveBorder = KeepwiseDestructiveDark.copy(alpha = 0.65f),
    interactiveAccent = KeepwiseInteractiveAccentDark
)

private val AmoledKeepwiseSemanticColors = KeepwiseSemanticColors(
    warrantyActive = WarrantyActiveDark,
    warrantyActiveContainer = WarrantyActiveContainerDark,
    warrantyExpiring = WarrantyExpiringDark,
    warrantyExpiringContainer = Color(0xFF331502),
    warrantyExpired = WarrantyExpiredDark,
    warrantyExpiredContainer = Color(0xFF3B0707),
    warrantyNone = WarrantyNoneDark,
    warrantyNoneContainer = Color(0xFF111827),
    heroStart = Color(0xFF0A0E14),
    heroMid = Color(0xFF0F1722),
    heroEnd = Color(0xFF0A0E14),
    accentTeal = KeepwisePrimaryAmoled,
    destructive = KeepwiseDestructiveDark,
    destructiveContainer = KeepwiseDestructiveContainerAmoled,
    destructiveBorder = KeepwiseDestructiveDark.copy(alpha = 0.65f),
    interactiveAccent = KeepwiseInteractiveAccentDark
)

val LocalKeepwiseColors = staticCompositionLocalOf { LightKeepwiseSemanticColors }

private val LightColorScheme = lightColorScheme(
    primary = KeepwisePrimaryLight,
    onPrimary = KeepwiseOnPrimaryLight,
    primaryContainer = KeepwisePrimaryContainerLight,
    onPrimaryContainer = KeepwiseOnPrimaryContainerLight,
    secondary = KeepwiseSecondaryLight,
    onSecondary = KeepwiseOnSecondaryLight,
    secondaryContainer = KeepwiseSecondaryContainerLight,
    onSecondaryContainer = KeepwiseOnSecondaryContainerLight,
    tertiary = KeepwiseTertiaryLight,
    onTertiary = KeepwiseOnTertiaryLight,
    tertiaryContainer = KeepwiseTertiaryContainerLight,
    onTertiaryContainer = KeepwiseOnTertiaryContainerLight,
    background = KeepwiseBackgroundLight,
    onBackground = KeepwiseOnBackgroundLight,
    surface = KeepwiseSurfaceLight,
    onSurface = KeepwiseOnSurfaceLight,
    surfaceVariant = KeepwiseSurfaceVariantLight,
    onSurfaceVariant = KeepwiseOnSurfaceVariantLight,
    outline = KeepwiseOutlineLight,
    outlineVariant = KeepwiseOutlineVariantLight,
    error = KeepwiseErrorLight,
    onError = KeepwiseOnErrorLight,
    errorContainer = KeepwiseErrorContainerLight,
    onErrorContainer = KeepwiseOnErrorContainerLight
)

private val DarkColorScheme = darkColorScheme(
    primary = KeepwisePrimaryDark,
    onPrimary = KeepwiseOnPrimaryDark,
    primaryContainer = KeepwisePrimaryContainerDark,
    onPrimaryContainer = KeepwiseOnPrimaryContainerDark,
    secondary = KeepwiseSecondaryDark,
    onSecondary = KeepwiseOnSecondaryDark,
    secondaryContainer = KeepwiseSecondaryContainerDark,
    onSecondaryContainer = KeepwiseOnSecondaryContainerDark,
    tertiary = KeepwiseTertiaryDark,
    onTertiary = KeepwiseOnTertiaryDark,
    tertiaryContainer = KeepwiseTertiaryContainerDark,
    onTertiaryContainer = KeepwiseOnTertiaryContainerDark,
    background = KeepwiseBackgroundDark,
    onBackground = KeepwiseOnBackgroundDark,
    surface = KeepwiseSurfaceDark,
    onSurface = KeepwiseOnSurfaceDark,
    surfaceVariant = KeepwiseSurfaceVariantDark,
    onSurfaceVariant = KeepwiseOnSurfaceVariantDark,
    outline = KeepwiseOutlineDark,
    outlineVariant = KeepwiseOutlineVariantDark,
    error = KeepwiseErrorDark,
    onError = KeepwiseOnErrorDark,
    errorContainer = KeepwiseErrorContainerDark,
    onErrorContainer = KeepwiseOnErrorContainerDark
)

val AmoledColorScheme = darkColorScheme(
    primary = KeepwisePrimaryAmoled,
    onPrimary = KeepwiseOnPrimaryAmoled,
    primaryContainer = KeepwisePrimaryContainerAmoled,
    onPrimaryContainer = KeepwiseOnPrimaryContainerAmoled,
    secondary = KeepwiseSecondaryAmoled,
    onSecondary = KeepwiseOnSecondaryAmoled,
    secondaryContainer = KeepwiseSecondaryContainerAmoled,
    onSecondaryContainer = KeepwiseOnSecondaryContainerAmoled,
    tertiary = KeepwiseTertiaryDark,
    onTertiary = KeepwiseOnTertiaryDark,
    tertiaryContainer = KeepwiseTertiaryContainerDark,
    onTertiaryContainer = KeepwiseOnTertiaryContainerDark,
    background = KeepwiseBackgroundAmoled,
    onBackground = KeepwiseOnBackgroundAmoled,
    surface = KeepwiseSurfaceAmoled,
    onSurface = KeepwiseOnSurfaceAmoled,
    surfaceVariant = KeepwiseSurfaceVariantAmoled,
    onSurfaceVariant = KeepwiseOnSurfaceVariantAmoled,
    outline = KeepwiseOutlineAmoled,
    outlineVariant = KeepwiseOutlineVariantAmoled,
    error = KeepwiseErrorDark,
    onError = KeepwiseOnErrorDark,
    errorContainer = KeepwiseErrorContainerDark,
    onErrorContainer = KeepwiseOnErrorContainerDark
)

object KeepwiseDesignTokens {
    object Spacing {
        val xxs = 2.dp
        val xs = 4.dp
        val sm = 8.dp
        val md = 12.dp
        val lg = 16.dp
        val xl = 20.dp
        val xxl = 24.dp
        val xxxl = 32.dp
    }
    object Elevation {
        val Level0 = 0.dp
        val Level1 = 1.dp
        val Level2 = 3.dp
        val Level3 = 6.dp
    }
    object Navigation {
        val BarHeight = 72.dp
        val IconSize = 24.dp
        val LabelSize = 12.sp
    }
}

val KeepwiseShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

internal fun bestOnColor(background: Color): Color =
    if (background.luminance() > 0.34f) Color(0xFF0A0E14) else Color.White

internal fun resolveInteractiveAccent(accent: Color, surface: Color, isDark: Boolean): Color {
    if (!isDark && accent == KeepwisePhthaloGreen) return KeepwisePhthaloGreen
    if (isDark && accent == KeepwisePhthaloGreen) return KeepwiseInteractiveAccentDark
    if (ColorUtils.calculateContrast(accent.toArgb(), surface.toArgb()) >= 4.5) return accent
    val blendTarget = if (isDark) Color.White else Color(0xFF0A0E14)
    for (step in 1..10) {
        val blended = Color(ColorUtils.blendARGB(accent.toArgb(), blendTarget.toArgb(), step * 0.08f))
        if (ColorUtils.calculateContrast(blended.toArgb(), surface.toArgb()) >= 4.5) return blended
    }
    return bestOnColor(surface)
}

@Composable
fun KeepwiseTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    themeMode: String = "SYSTEM",
    useDynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val isSystemDark = isSystemInDarkTheme()

    val isDark = when (themeMode) {
        "LIGHT" -> false
        "DARK", "AMOLED" -> true
        else -> isSystemDark
    }

    val isAmoled = themeMode == "AMOLED"
    val supportsDynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && useDynamicColor

    val basePalette = when {
        isAmoled -> AmoledColorScheme
        isDark -> DarkColorScheme
        else -> LightColorScheme
    }
    val finalColorScheme = when {
        supportsDynamic && isAmoled -> {
            dynamicDarkColorScheme(context).copy(
                primary = basePalette.primary,
                onPrimary = basePalette.onPrimary,
                primaryContainer = basePalette.primaryContainer,
                onPrimaryContainer = basePalette.onPrimaryContainer,
                secondary = basePalette.secondary,
                onSecondary = basePalette.onSecondary,
                secondaryContainer = basePalette.secondaryContainer,
                onSecondaryContainer = basePalette.onSecondaryContainer,
                background = KeepwiseBackgroundAmoled,
                surface = KeepwiseSurfaceAmoled,
                surfaceVariant = KeepwiseSurfaceVariantAmoled,
                outline = KeepwiseOutlineAmoled,
                outlineVariant = KeepwiseOutlineVariantAmoled
            )
        }
        supportsDynamic && isDark -> {
            dynamicDarkColorScheme(context).copy(
                primary = basePalette.primary,
                onPrimary = basePalette.onPrimary,
                primaryContainer = basePalette.primaryContainer,
                onPrimaryContainer = basePalette.onPrimaryContainer,
                secondary = basePalette.secondary,
                onSecondary = basePalette.onSecondary,
                secondaryContainer = basePalette.secondaryContainer,
                onSecondaryContainer = basePalette.onSecondaryContainer,
                background = KeepwiseBackgroundDark,
                surface = KeepwiseSurfaceDark,
                surfaceVariant = KeepwiseSurfaceVariantDark,
                outline = KeepwiseOutlineDark,
                outlineVariant = KeepwiseOutlineVariantDark
            )
        }
        supportsDynamic && !isDark -> {
            dynamicLightColorScheme(context).copy(
                primary = basePalette.primary,
                onPrimary = basePalette.onPrimary,
                primaryContainer = basePalette.primaryContainer,
                onPrimaryContainer = basePalette.onPrimaryContainer,
                secondary = basePalette.secondary,
                onSecondary = basePalette.onSecondary,
                secondaryContainer = basePalette.secondaryContainer,
                onSecondaryContainer = basePalette.onSecondaryContainer,
                background = KeepwiseBackgroundLight,
                surface = KeepwiseSurfaceLight,
                surfaceVariant = KeepwiseSurfaceVariantLight,
                outline = KeepwiseOutlineLight,
                outlineVariant = KeepwiseOutlineVariantLight
            )
        }
        else -> basePalette
    }

    val baseSemanticColors = when {
        isAmoled -> AmoledKeepwiseSemanticColors
        isDark -> DarkKeepwiseSemanticColors
        else -> LightKeepwiseSemanticColors
    }
    val semanticColors = baseSemanticColors.copy(
        interactiveAccent = resolveInteractiveAccent(
            accent = finalColorScheme.primary,
            surface = finalColorScheme.surface,
            isDark = isDark
        )
    )

    CompositionLocalProvider(
        LocalKeepwiseColors provides semanticColors
    ) {
        MaterialTheme(
            colorScheme = finalColorScheme,
            typography = KeepwiseTypography,
            shapes = KeepwiseShapes,
            content = content
        )
    }
}

/**
 * Authoritative shared styling rules consumed across all Keepwise screens.
 * Keeps brand primary (#065949) intact while providing legible dark/AMOLED tonal contrast.
 */
object KeepwiseComponentStyles {

    val DefaultCornerRadius: Dp = 10.dp
    val DefaultBorderThickness: Dp = 1.dp

    val accentColor: Color
        @Composable get() = LocalKeepwiseColors.current.interactiveAccent

    @Composable
    fun buttonShape(compact: Boolean = false): RoundedCornerShape =
        RoundedCornerShape(if (compact) 8.dp else DefaultCornerRadius)

    @Composable
    fun primaryButtonColors(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
    )

    @Composable
    fun destructiveButtonColors(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = KeepwiseDestructiveButton,
        contentColor = Color.White,
        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
    )

    @Composable
    fun neutralTextButtonColors(): ButtonColors = ButtonDefaults.textButtonColors(
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    )

    @Composable
    fun outlinedButtonColors(emphasized: Boolean = true): ButtonColors = ButtonDefaults.outlinedButtonColors(
        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (emphasized) 0.32f else 0.16f),
        contentColor = if (emphasized) MaterialTheme.colorScheme.onSurface else accentColor,
        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.15f),
        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    )

    @Composable
    fun outlinedButtonBorder(enabled: Boolean = true, emphasized: Boolean = true): BorderStroke {
        val color = when {
            !enabled -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            emphasized -> accentColor.copy(alpha = 0.72f)
            else -> MaterialTheme.colorScheme.outline
        }
        return BorderStroke(DefaultBorderThickness, color)
    }

    @Composable
    fun textButtonColors(): ButtonColors = ButtonDefaults.textButtonColors(
        contentColor = accentColor,
        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    )

    @Composable
    fun textFieldColors(): TextFieldColors {
        val accent = accentColor
        return OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surface,
            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
            focusedBorderColor = accent,
            focusedLabelColor = accent,
            cursorColor = accent,
            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
            unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            focusedTrailingIconColor = accent,
            unfocusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
            errorBorderColor = MaterialTheme.colorScheme.error,
            errorLabelColor = MaterialTheme.colorScheme.error
        )
    }

    @Composable
    fun chipContainerColor(selected: Boolean): Color =
        if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface

    @Composable
    fun chipBorderColor(selected: Boolean): Color =
        if (selected) accentColor else MaterialTheme.colorScheme.outline

    @Composable
    fun chipTextColor(selected: Boolean): Color =
        if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface

    @Composable
    fun chipBorder(selected: Boolean): BorderStroke = BorderStroke(
        width = if (selected) 1.3.dp else DefaultBorderThickness,
        color = chipBorderColor(selected)
    )

    @Composable
    fun filterChipColors(): SelectableChipColors = FilterChipDefaults.filterChipColors(
        containerColor = MaterialTheme.colorScheme.surface,
        labelColor = MaterialTheme.colorScheme.onSurface,
        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        selectedLeadingIconColor = accentColor
    )

    @Composable
    fun sliderColors(): SliderColors = SliderDefaults.colors(
        thumbColor = accentColor,
        activeTrackColor = accentColor,
        inactiveTrackColor = MaterialTheme.colorScheme.outlineVariant
    )

    @Composable
    fun switchColors(): SwitchColors {
        val accent = accentColor
        return SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = MaterialTheme.colorScheme.primary,
            checkedBorderColor = accent,
            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            uncheckedBorderColor = MaterialTheme.colorScheme.outline
        )
    }

    @Composable
    fun radioButtonColors(): RadioButtonColors = RadioButtonDefaults.colors(
        selectedColor = accentColor,
        unselectedColor = MaterialTheme.colorScheme.outline
    )

    @Composable
    fun checkboxColors(): CheckboxColors = CheckboxDefaults.colors(
        checkedColor = MaterialTheme.colorScheme.primary,
        checkmarkColor = Color.White,
        uncheckedColor = MaterialTheme.colorScheme.outline
    )

    @Composable
    fun cardColors(): CardColors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surface
    )

    @Composable
    fun cardBorder(selected: Boolean = false): BorderStroke = BorderStroke(
        width = if (selected) 1.4.dp else DefaultBorderThickness,
        color = if (selected) accentColor else MaterialTheme.colorScheme.outlineVariant
    )

    @Composable
    fun cardContainerColor(selected: Boolean = false): Color =
        if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
}
