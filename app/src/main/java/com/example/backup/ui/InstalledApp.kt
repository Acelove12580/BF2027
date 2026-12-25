package com.example.backup.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap

@Immutable
data class InstalledApp(
    val packageName: String,
    val name: String,
    val icon: ImageBitmap,
    val isInstalled: Boolean?,
    val installTime: Long = 0L
)
