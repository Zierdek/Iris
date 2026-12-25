package dev.daniil.iris

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Something that has to go on with the screen off. [stop] is what the button in the notification does. */
data class Work(
    val title: String,
    val detail: String = "",
    val percent: Int? = null,
    val usesLocation: Boolean = false,
    val stop: () -> Unit,
)

/**
 * The list of things that are going on. While it is not empty, [KeepAliveService] runs, and
 * Android then treats the app as if you were looking at it.
 */
class KeepAlive(private val context: Context) {
    private val _works = MutableStateFlow<Map<String, Work>>(emptyMap())
    val works: StateFlow<Map<String, Work>> = _works.asStateFlow()

    fun begin(key: String, work: Work) {
        _works.update { it + (key to work) }
        try {
            context.startForegroundService(Intent(context, KeepAliveService::class.java))
        } catch (e: IllegalStateException) {
            // Android only allows this while the app is on screen. The work still runs, but
            // without protection.
        }
    }

    /** Does nothing after [end], so a late progress report cannot bring finished work back. */
    fun update(key: String, detail: String, percent: Int? = null) = _works.update { all ->
        val work = all[key]
        if (work == null || (work.detail == detail && work.percent == percent)) all
        else all + (key to work.copy(detail = detail, percent = percent))
    }

    fun end(key: String) = _works.update { it - key }
}

/**
 * A foreground service: a promise to the user, in the form of a notification, that something
 * useful is going on. In return Android does not freeze the app.
 */
class KeepAliveService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private lateinit var keepAlive: KeepAlive
    private lateinit var wakeLock: PowerManager.WakeLock
    private var shownType = 0
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        keepAlive = (application as IrisApp).keepAlive
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            // Low: it shows up, but without a sound.
            NotificationChannel(CHANNEL, "Work in progress", NotificationManager.IMPORTANCE_LOW),
        )
        // The service keeps the app alive, but the processor may still go to sleep with the screen
        // off. This lock keeps it awake.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iris:work")
            .apply { setReferenceCounted(false) }
        show(keepAlive.works.value)

        scope.launch {
            // A StateFlow skips what we are too slow for, so with the delay below this shows at most
            // two updates a second, and always the latest one.
            keepAlive.works.collect { works ->
                if (works.isEmpty()) {
                    finish()
                } else {
                    show(works)
                }
                delay(500)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        // Every start has to be answered with startForeground, also when we were running already.
        shownType = 0
        show(keepAlive.works.value)
        if (intent?.action == STOP) keepAlive.works.value.values.firstOrNull()?.stop?.invoke()
        if (keepAlive.works.value.isEmpty()) finish()
        return START_NOT_STICKY
    }

    private fun finish() {
        wakeLock.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        shownType = 0
        // With the number: if new work was started in the meantime, Android ignores this.
        stopSelf(lastStart)
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock.release()
        super.onDestroy()
    }

    private fun show(works: Map<String, Work>) {
        // A GPS track does not need the processor in between two positions.
        if (works.values.any { !it.usesLocation }) wakeLock.acquire(SIX_HOURS) else wakeLock.release()

        var type = 0
        if (works.isEmpty() || works.values.any { !it.usesLocation }) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        if (works.values.any { it.usesLocation }) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (type == shownType) {
            getSystemService(NotificationManager::class.java).notify(ID, notification(works))
            return
        }
        try {
            startForeground(ID, notification(works), type)
        } catch (e: SecurityException) {
            // Android takes the location type away when you revoke the permission.
            startForeground(ID, notification(works), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        }
        shownType = type
    }

    private fun notification(works: Map<String, Work>): Notification {
        val work = works.values.firstOrNull()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, KeepAliveService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_aperture)
            .setContentTitle(work?.title ?: "Iris")
            .setContentText(work?.detail.orEmpty())
            .setSubText(if (works.size > 1) "and ${works.size - 1} more" else null)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply {
                work?.percent?.let { setProgress(100, it, false) }
                if (work != null) addAction(Notification.Action.Builder(null, "Stop", stop).build())
            }
            .build()
    }

    private companion object {
        const val CHANNEL = "work"
        const val ID = 1
        const val STOP = "dev.daniil.iris.STOP"
        const val SIX_HOURS = 6 * 60 * 60 * 1000L
    }
}
