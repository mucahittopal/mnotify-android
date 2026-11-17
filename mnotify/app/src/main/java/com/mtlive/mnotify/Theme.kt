package com.mtlive.mnotify

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

// Uygulama ikonundaki koyu turkuaz ve açık vurgu rengi. Android 12+ cihazlarda
// sistemin duvar kağıdından türettiği renkler tercih ediliyor.
private val Teal = Color(0xFF0F4C5C)
private val TealLight = Color(0xFF7FDBDA)
private val Sand = Color(0xFFE8C468)

private val Light = lightColorScheme(
    primary = Teal,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFB8E6E4),
    onPrimaryContainer = Color(0xFF00201F),
    secondary = Color(0xFF3F6462),
    secondaryContainer = Color(0xFFC2E8E5),
    tertiary = Color(0xFF7A5900),
    tertiaryContainer = Sand,
    surfaceTint = Teal
)

private val Dark = darkColorScheme(
    primary = TealLight,
    onPrimary = Color(0xFF003735),
    primaryContainer = Color(0xFF00504D),
    onPrimaryContainer = Color(0xFF9FF3F0),
    secondary = Color(0xFFA6CCC9),
    secondaryContainer = Color(0xFF274A49),
    tertiary = Sand,
    tertiaryContainer = Color(0xFF5C4300),
    surfaceTint = TealLight
)

// Kartlar, düğmeler ve alanlar aynı yumuşak köşe ailesinden.
private val Rounded = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun MNotifyTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current

    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)

        dark -> Dark
        else -> Light
    }

    // Durum çubuğu simgeleri arka planla aynı tonda kaybolmasın.
    (ctx as? Activity)?.window?.let { w ->
        WindowCompat.getInsetsController(w, w.decorView).isAppearanceLightStatusBars = !dark
    }

    MaterialTheme(colorScheme = scheme, shapes = Rounded, content = content)
}
