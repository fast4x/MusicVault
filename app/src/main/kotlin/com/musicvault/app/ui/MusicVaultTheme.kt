package com.musicvault.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Tema Compose di MusicVault.
 *
 * Il colore primario riprende il verde del launcher (colors.xml, #1B5E20)
 * e viene schiarito nel tema scuro per mantenere il contrasto M3.
 * Tutto il resto dello schema e' quello predefinito di Material 3.
 */

private val LightColors = lightColorScheme(
    primary = Color(0xFF1B5E20),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA5D6A7),
    onPrimaryContainer = Color(0xFF0B3D0E),
    secondary = Color(0xFF3D6B44),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD7E8D3),
    onSecondaryContainer = Color(0xFF0B3D0E)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF81C784),
    onPrimary = Color(0xFF00390B),
    primaryContainer = Color(0xFF245C2A),
    onPrimaryContainer = Color(0xFFA5D6A7),
    secondary = Color(0xFFA3C9A5),
    onSecondary = Color(0xFF0B3D0E),
    secondaryContainer = Color(0xFF2B4A30),
    onSecondaryContainer = Color(0xFFD7E8D3)
)

@Composable
fun MusicVaultTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) DarkColors else LightColors
    MaterialTheme(colorScheme = colors, content = content)
}
