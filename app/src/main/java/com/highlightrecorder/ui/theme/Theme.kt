package com.highlightrecorder.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * SODAYO 取证品牌主题（D-95）。
 * 与 Windows D-93 共用识别：#283EBB 品牌蓝、深海军底、浅蓝主操作。
 * 本产品是游戏旁路工具，固定深色，避免系统浅色把品牌与录制态冲淡。
 */
private val BrandColors = darkColorScheme(
    primary = Color(0xFFA3C2FF),
    onPrimary = Color(0xFF081838),
    primaryContainer = Color(0xFF213866),
    onPrimaryContainer = Color(0xFFC8DBFF),
    secondary = Color(0xFF88B0FF),
    onSecondary = Color(0xFF081838),
    secondaryContainer = Color(0xFF263451),
    onSecondaryContainer = Color(0xFFD7E4FF),
    background = Color(0xFF0C1120),
    onBackground = Color(0xFFF4F7FF),
    surface = Color(0xFF171F33),
    onSurface = Color(0xFFF4F7FF),
    surfaceVariant = Color(0xFF202A40),
    onSurfaceVariant = Color(0xFFA4B1CD),
    outline = Color(0xFF354464),
    error = Color(0xFFFF8685),
    onError = Color(0xFF3A0908),
    errorContainer = Color(0xFF4A1D1D),
    onErrorContainer = Color(0xFFFFDAD6),
)

@Composable
fun HighlightRecorderTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = BrandColors,
        content = content,
    )
}
