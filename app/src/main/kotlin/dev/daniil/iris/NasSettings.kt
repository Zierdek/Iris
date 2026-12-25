package dev.daniil.iris

import android.content.Context

/** Where to upload to, and what has been uploaded. Kept in the app's private storage. */
class NasSettings(context: Context) {
    private val prefs = context.getSharedPreferences("nas", Context.MODE_PRIVATE)

    var address: String
        get() = prefs.getString("address", null).orEmpty()
        set(value) = prefs.edit().putString("address", value.trim()).apply()

    var token: String
        get() = prefs.getString("token", null).orEmpty()
        set(value) = prefs.edit().putString("token", value.trim()).apply()

    var useMobileData: Boolean
        get() = prefs.getBoolean("mobile", false)
        set(value) = prefs.edit().putBoolean("mobile", value).apply()

    val isSet get() = address.isNotEmpty() && token.isNotEmpty()

    // A copy, because Android does not allow changing the set it hands out.
    val uploaded: Set<String> get() = prefs.getStringSet("uploaded", null).orEmpty().toSet()

    fun markUploaded(key: String) = prefs.edit().putStringSet("uploaded", uploaded + key).apply()
}
