package com.tgstream.app

import android.content.Context

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("tgstream_prefs", Context.MODE_PRIVATE)

    var apiId: Int
        get() = prefs.getInt(KEY_API_ID, 0)
        set(value) = prefs.edit().putInt(KEY_API_ID, value).apply()

    var apiHash: String
        get() = prefs.getString(KEY_API_HASH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_HASH, value.trim()).apply()

    fun hasCredentials(): Boolean = apiId > 0 && apiHash.isNotBlank()

    fun clearCredentials() {
        prefs.edit().remove(KEY_API_ID).remove(KEY_API_HASH).apply()
    }

    companion object {
        private const val KEY_API_ID = "api_id"
        private const val KEY_API_HASH = "api_hash"
    }
}
