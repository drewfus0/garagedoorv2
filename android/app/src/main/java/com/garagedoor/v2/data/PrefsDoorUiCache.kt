package com.garagedoor.v2.data

import android.content.Context

/**
 * Lightweight SharedPreferences cache of each door's chosen color & icon so Offline LAN mode
 * and Android Auto can display them immediately before cloud sync completes.
 */
class PrefsDoorUiCache(context: Context) : DoorUiCache {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun get(deviceId: String): DoorUi? {
        val colorRaw = prefs.getString("$PREFIX_COLOR$deviceId", null)
        val iconRaw = prefs.getString("$PREFIX_ICON$deviceId", null)
        if (colorRaw == null && iconRaw == null) return null
        return DoorUi(
            color = DoorColor.fromWire(colorRaw),
            icon = DoorIcon.fromWire(iconRaw)
        )
    }

    override fun save(deviceId: String, ui: DoorUi) {
        prefs.edit()
            .putString("$PREFIX_COLOR$deviceId", ui.color.wireValue)
            .putString("$PREFIX_ICON$deviceId", ui.icon.wireValue)
            .apply()
    }

    override fun clearAll() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val PREFS_NAME = "garage_door_ui_cache"
        const val PREFIX_COLOR = "color_"
        const val PREFIX_ICON = "icon_"
    }
}
