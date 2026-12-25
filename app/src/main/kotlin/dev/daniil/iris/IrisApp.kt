package dev.daniil.iris

import android.app.Application

/**
 * Lives as long as the app's process, so longer than any screen. The camera connection belongs
 * here: saving has to go on when you swipe the screen away.
 */
class IrisApp : Application() {
    val keepAlive by lazy { KeepAlive(this) }
    val connection by lazy { CameraConnection(this, keepAlive) }
    val gps by lazy { GpsLog(this, keepAlive) }
}
