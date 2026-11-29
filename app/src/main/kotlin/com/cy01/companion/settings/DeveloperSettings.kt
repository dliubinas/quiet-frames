package com.cy01.companion.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Device-local visibility preference only. It never starts or cancels an operation. */
class DeveloperSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("developer_tools", Context.MODE_PRIVATE)
    private val _enabled = MutableStateFlow(preferences.getBoolean("enabled", false))
    val enabled = _enabled.asStateFlow()
    fun setEnabled(enabled: Boolean) {
        preferences.edit().putBoolean("enabled", enabled).apply()
        _enabled.value = enabled
    }
}
