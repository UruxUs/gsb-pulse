package com.gsbpulse.android.ui.theme

import android.app.Activity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.gsbpulse.android.data.AppTheme

/**
 * GSB Pulse Flat Anti-Slop Color System — matching desktop's 4 themes 1:1.
 */
data class PulseColors(
    val isLight: Boolean,
    val bgCanvas: Color,
    val bgBar: Color,
    val bgPanel: Color,
    val bgElevated: Color,
    val bgWell: Color,
    val border: Color,
    val borderStrong: Color,
    val text1: Color,
    val text2: Color,
    val text3: Color,
    val olive: Color,
    val oliveSoft: Color,
    val brass: Color,
    val brassSoft: Color,
    val steel: Color,
    val steelSoft: Color,
    val crimson: Color,
    val crimsonSoft: Color,
    val primaryButtonFg: Color,
)

val KomutaColors = PulseColors(
    isLight = false,
    bgCanvas = Color(0xFF191D21),
    bgBar = Color(0xFF14181B),
    bgPanel = Color(0xFF21262C),
    bgElevated = Color(0xFF282E36),
    bgWell = Color(0xFF15191D),
    border = Color(0xFF343C45),
    borderStrong = Color(0xFF4A5460),
    text1 = Color(0xFFE6E2D6),
    text2 = Color(0xFFA0A39D),
    text3 = Color(0xFF6E7378),
    olive = Color(0xFF5B9A6F),
    oliveSoft = Color(0x295B9A6F),
    brass = Color(0xFFC8A24B),
    brassSoft = Color(0x26C8A24B),
    steel = Color(0xFF5E89AD),
    steelSoft = Color(0x295E89AD),
    crimson = Color(0xFFC75A54),
    crimsonSoft = Color(0x26C75A54),
    primaryButtonFg = Color(0xFF111512),
)

val KagitColors = PulseColors(
    isLight = true,
    bgCanvas = Color(0xFFEBE6DB),
    bgBar = Color(0xFFE3DDD0),
    bgPanel = Color(0xFFF5F2EA),
    bgElevated = Color(0xFFFDFBF6),
    bgWell = Color(0xFFE8E2D5),
    border = Color(0xFFCFC7B6),
    borderStrong = Color(0xFFB0A692),
    text1 = Color(0xFF1F2428),
    text2 = Color(0xFF525960),
    text3 = Color(0xFF798086),
    olive = Color(0xFF2F724D),
    oliveSoft = Color(0x1F2F724D),
    brass = Color(0xFF9A7423),
    brassSoft = Color(0x1F9A7423),
    steel = Color(0xFF2E6087),
    steelSoft = Color(0x1F2E6087),
    crimson = Color(0xFFA83C36),
    crimsonSoft = Color(0x1FA83C36),
    primaryButtonFg = Color(0xFFF8FAF8),
)

val FosforColors = PulseColors(
    isLight = false,
    bgCanvas = Color(0xFF0F1310),
    bgBar = Color(0xFF0B0E0C),
    bgPanel = Color(0xFF141A15),
    bgElevated = Color(0xFF1A221C),
    bgWell = Color(0xFF0C100D),
    border = Color(0xFF28362A),
    borderStrong = Color(0xFF3D5240),
    text1 = Color(0xFFD9E6D8),
    text2 = Color(0xFF8AA08C),
    text3 = Color(0xFF576B59),
    olive = Color(0xFF62B878),
    oliveSoft = Color(0x2462B878),
    brass = Color(0xFFD4A64A),
    brassSoft = Color(0x24D4A64A),
    steel = Color(0xFF6CA6A2),
    steelSoft = Color(0x246CA6A2),
    crimson = Color(0xFFD1645C),
    crimsonSoft = Color(0x24D1645C),
    primaryButtonFg = Color(0xFF0B100C),
)

val GrafitColors = PulseColors(
    isLight = false,
    bgCanvas = Color(0xFF121417),
    bgBar = Color(0xFF0E1013),
    bgPanel = Color(0xFF181B20),
    bgElevated = Color(0xFF1F232A),
    bgWell = Color(0xFF101216),
    border = Color(0xFF2A2F38),
    borderStrong = Color(0xFF3E4552),
    text1 = Color(0xFFE4E7EC),
    text2 = Color(0xFF9AA2B0),
    text3 = Color(0xFF666F7D),
    olive = Color(0xFF4CA877),
    oliveSoft = Color(0x244CA877),
    brass = Color(0xFFD2A44F),
    brassSoft = Color(0x24D2A44F),
    steel = Color(0xFF6495C4),
    steelSoft = Color(0x246495C4),
    crimson = Color(0xFFD0605B),
    crimsonSoft = Color(0x24D0605B),
    primaryButtonFg = Color(0xFF0E1310),
)

val LocalPulseColors = staticCompositionLocalOf { KomutaColors }

fun colorsForTheme(theme: AppTheme): PulseColors = when (theme) {
    AppTheme.KOMUTA -> KomutaColors
    AppTheme.KAGIT -> KagitColors
    AppTheme.FOSFOR -> FosforColors
    AppTheme.GRAFIT -> GrafitColors
}

@Composable
fun GsbPulseTheme(
    appTheme: AppTheme,
    content: @Composable () -> Unit,
) {
    val c = colorsForTheme(appTheme)
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            @Suppress("DEPRECATION")
            window.statusBarColor = c.bgCanvas.toArgb()
            @Suppress("DEPRECATION")
            window.navigationBarColor = c.bgBar.toArgb()
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = c.isLight
            controller.isAppearanceLightNavigationBars = c.isLight
        }
    }

    val m3Scheme = if (c.isLight) {
        lightColorScheme(
            primary = c.olive,
            onPrimary = c.primaryButtonFg,
            secondary = c.brass,
            background = c.bgCanvas,
            surface = c.bgPanel,
            onBackground = c.text1,
            onSurface = c.text1,
            error = c.crimson,
        )
    } else {
        darkColorScheme(
            primary = c.olive,
            onPrimary = c.primaryButtonFg,
            secondary = c.brass,
            background = c.bgCanvas,
            surface = c.bgPanel,
            onBackground = c.text1,
            onSurface = c.text1,
            error = c.crimson,
        )
    }

    CompositionLocalProvider(LocalPulseColors provides c) {
        MaterialTheme(
            colorScheme = m3Scheme,
            content = content,
        )
    }
}
