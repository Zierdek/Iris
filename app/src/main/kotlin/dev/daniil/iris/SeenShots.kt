package dev.daniil.iris

import android.content.Context

/** Remembers, for one camera, up to which shot "Save new" has been. */
class SeenShots(context: Context, private val camera: String) {
    private val prefs = context.getSharedPreferences("seen", Context.MODE_PRIVATE)

    var last: String?
        get() = prefs.getString(camera, null)
        set(value) = prefs.edit().putString(camera, value).apply()
}
