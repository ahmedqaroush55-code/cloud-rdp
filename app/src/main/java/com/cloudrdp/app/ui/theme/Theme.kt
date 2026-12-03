package com.cloudrdp.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val CloudRdpDarkScheme = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF04131E),
    secondary = Color(0xFF22D3EE),
    background = Color(0xFF0B1220),
    surface = Color(0xFF111C30),
    onBackground = Color(0xFFE2E8F0),
    onSurface = Color(0xFFE2E8F0),
)

@Composable
fun CloudRdpTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CloudRdpDarkScheme,
        content = content,
    )
}
