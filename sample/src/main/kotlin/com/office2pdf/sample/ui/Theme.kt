/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.sample.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Visual language: a print-shop instrument panel.
 *
 * The app is a workbench for a document engine, so the surfaces are press-room
 * graphite, document pages are bright paper, and exactly one hot ink carries
 * every action, every progress signal and every warning. Status is never
 * encoded by colour alone — the lamp is filled or hollow and always paired with
 * a word.
 */
object Bench {
    val graphite = Color(0xFF0E1214)
    val panel = Color(0xFF161C1F)
    val hairline = Color(0xFF283236)
    val bone = Color(0xFFECE9E2)
    val muted = Color(0xFF93A1A7)
    val hotInk = Color(0xFFFF6B35)
    val hotInkSoft = Color(0xFFFFB08C)
    val paper = Color(0xFFF7F5EF)
}

private val BenchColors = darkColorScheme(
    primary = Bench.hotInk,
    onPrimary = Bench.graphite,
    primaryContainer = Bench.hotInkSoft,
    onPrimaryContainer = Bench.graphite,
    secondary = Bench.bone,
    onSecondary = Bench.graphite,
    background = Bench.graphite,
    onBackground = Bench.bone,
    surface = Bench.panel,
    onSurface = Bench.bone,
    surfaceVariant = Bench.panel,
    onSurfaceVariant = Bench.muted,
    outline = Bench.hairline,
    outlineVariant = Bench.hairline,
    error = Bench.hotInk,
    onError = Bench.graphite,
    scrim = Color(0xCC000000),
)

/**
 * Three families, three jobs: serif speaks for the *document*, monospace for
 * *instrument readings* (abi, version, sizes, percentages) and the system sans
 * for everything the person is meant to read and act on.
 */
private val BenchTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Normal,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.3).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Normal,
        fontSize = 22.sp,
        lineHeight = 28.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.1.sp,
    ),
)

@Composable
fun Office2PdfTheme(content: @Composable () -> Unit) {
    // The bench is deliberately dark in every system mode: it is a work surface,
    // not a page. Document previews supply the white.
    isSystemInDarkTheme()
    MaterialTheme(colorScheme = BenchColors, typography = BenchTypography, content = content)
}

/** Hairline used to separate instrument sections. */
val HairlineThickness = 1.dp
