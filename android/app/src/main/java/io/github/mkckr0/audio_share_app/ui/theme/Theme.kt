/*
 *    AudioDrop theme — the light, cool palette shared with the desktop app.
 *
 *    Radix light scales: slate for neutrals, teal for the accent, sky for the tinted surfaces. The
 *    previous near-black theme read as heavy for an app that mostly sits in the background; this
 *    one is airy and matches the PC side pixel for pixel.
 *
 *    The wallpaper-derived dynamic scheme stays removed: a user's wallpaper could turn the whole
 *    app orange, which is the opposite of "one product, one look".
 */

package io.github.mkckr0.audio_share_app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val AudioDropColors = lightColorScheme(
    // teal — primary actions. teal11 is used for anything that carries white text, because white
    // on teal9 is only 3.4:1 and fails AA at body size.
    primary = Color(0xFF00756A),            // teal11-ish, readable on light
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE0F8F3),   // teal3
    onPrimaryContainer = Color(0xFF0D3D38), // teal12

    secondary = Color(0xFF00749E),          // sky11
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE1F6FD), // sky3
    onSecondaryContainer = Color(0xFF1D3E56), // sky12

    tertiary = Color(0xFF0D9B8A),           // teal10 — "live" state
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE0F8F3),  // teal3
    onTertiaryContainer = Color(0xFF0D3D38),

    // Surfaces: canvas is a whisper of blue (sky1), cards are pure white so they lift off it.
    background = Color(0xFFF9FEFF),         // sky1
    onBackground = Color(0xFF1C2024),       // slate12
    surface = Color(0xFFFFFFFF),            // white
    onSurface = Color(0xFF1C2024),
    surfaceVariant = Color(0xFFF1FAFD),     // sky2 — nav bar / grouped rows
    onSurfaceVariant = Color(0xFF60646C),   // slate11
    surfaceContainer = Color(0xFFF1FAFD),   // sky2
    surfaceContainerHigh = Color(0xFFE1F6FD),  // sky3
    surfaceContainerHighest = Color(0xFFD1F0FA), // sky4

    outline = Color(0xFFB9BBC6),            // slate8
    outlineVariant = Color(0xFFD9D9E0),     // slate6

    error = Color(0xFFCE2C31),              // red11
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFEFEF),     // red2
    onErrorContainer = Color(0xFF641723),   // red12
)

@Composable
fun AppTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = AudioDropColors,
        typography = AppTypography,
        content = content
    )
}
