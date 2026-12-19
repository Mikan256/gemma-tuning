package com.mikan256.gemmachat

import android.content.Context

/**
 * Persists the paired server URL and API token with SharedPreferences.
 * Also keeps the pre-connection values used by the Connection screen.
 */
class SessionStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("gemma_chat_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_SERVER_URL, value).apply()
        }

    var token: String
        get() = prefs.getString(KEY_TOKEN, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_TOKEN, value).apply()
        }

    fun save(url: String, tokenValue: String) {
        prefs.edit()
            .putString(KEY_SERVER_URL, url)
            .putString(KEY_TOKEN, tokenValue)
            .apply()
    }

    fun clear() {
        prefs.edit()
            .remove(KEY_SERVER_URL)
            .remove(KEY_TOKEN)
            .apply()
    }

    companion object {
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_TOKEN = "api_token"
    }
}
