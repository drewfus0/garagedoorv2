package com.garagedoor.v2.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.garagedoor.v2.R
import com.garagedoor.v2.data.DoorColor
import com.garagedoor.v2.data.DoorIcon

@DrawableRes
fun DoorIcon.drawableRes(): Int = when (this) {
    DoorIcon.GARAGE -> R.drawable.ic_door_garage
    DoorIcon.CAR -> R.drawable.ic_door_car
    DoorIcon.HOME -> R.drawable.ic_door_home
    DoorIcon.WAREHOUSE -> R.drawable.ic_door_warehouse
    DoorIcon.WORKSHOP -> R.drawable.ic_door_workshop
    DoorIcon.GATE -> R.drawable.ic_door_gate
    DoorIcon.BIKE -> R.drawable.ic_door_bike
    DoorIcon.KEY -> R.drawable.ic_door_key
}

@Composable
fun DoorColor.accentColor(): Color =
    Color(if (isSystemInDarkTheme()) darkArgb else lightArgb)

@Composable
fun DoorColor.containerColor(): Color =
    Color(if (isSystemInDarkTheme()) darkContainerArgb else lightContainerArgb)

/** Semantic status colors matching the Web palette in both light and dark modes. */
object StatusPalette {
    @Composable
    fun closedBg(): Color = Color(if (isSystemInDarkTheme()) 0xFF052E16 else 0xFFDCFCE7)

    @Composable
    fun closedFg(): Color = Color(if (isSystemInDarkTheme()) 0xFF86EFAC else 0xFF166534)

    @Composable
    fun openBg(): Color = Color(if (isSystemInDarkTheme()) 0xFF451A03 else 0xFFFEF3C7)

    @Composable
    fun openFg(): Color = Color(if (isSystemInDarkTheme()) 0xFFFCD34D else 0xFF92400E)

    @Composable
    fun localBg(): Color = Color(if (isSystemInDarkTheme()) 0xFF172554 else 0xFFDBEAFE)

    @Composable
    fun localFg(): Color = Color(if (isSystemInDarkTheme()) 0xFF93C5FD else 0xFF1D4ED8)
}
