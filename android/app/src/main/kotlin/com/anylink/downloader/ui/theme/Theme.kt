package com.anylink.downloader.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val ObsidianColorScheme = darkColorScheme(
    primary = PrismCyan,
    onPrimary = ObsidianBg,
    secondary = PrismIndigo,
    onSecondary = TextPrimary,
    tertiary = PrismEmerald,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianSurfaceAlt,
    onSurfaceVariant = TextSecondary,
    outline = ObsidianBorder,
    error = PrismRose,
)

@Composable
fun AnyLinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ObsidianColorScheme,
        typography = Typography,
        content = content,
    )
}
