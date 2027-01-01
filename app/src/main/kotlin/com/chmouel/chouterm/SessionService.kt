package com.chmouel.chouterm

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import java.util.UUID

class ChouTermApp : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    internal val pasteboard by lazy { Pasteboard(this) }
    internal val model by lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(this))[TerminalModel::class.java]
    }
    // A stale alarm must never load the host library or initiate a connection.
    internal val sessions by lazy { BackgroundSessions(this, { model.disconnectAll() }, { model.error.value = it }) }
}

private const val DISCONNECT = "com.chmouel.chouterm.DISCONNECT"
private const val EXPIRE = "com.chmouel.chouterm.EXPIRE"
private const val CHANNEL = "sessions"

internal class BackgroundSessions(
    private val app: Application,
    private val disconnect: () -> Unit,
    private val report: (String) -> Unit,
    private val notificationsEnabledNow: () -> Boolean = {
        app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    },
    private val startForegroundService: (Intent) -> Unit = { app.startForegroundService(it) },
) {
    private val main = Handler(Looper.getMainLooper())
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val service = Intent(app, SessionService::class.java)
    private val timeout = Runnable { checkExpiry() }
    private var startedActivities = 0
    private var connected = false
    private var deadline = 0L
    private var token: String? = null
    private var pendingServiceStarts = 0
    private val pendingNotificationStates = java.util.ArrayDeque<Boolean>()
    private var serviceActive = false
    private var notificationsEnabled = false
    private var minutes = DEFAULT_MINUTES

    val description get() = backgroundDescription(minutes)
    val running get() = token != null

    fun activityStarted() {
        startedActivities++
        checkExpiry()
        cancelExpiry()
        sync()
    }

    fun activityStopped(changingConfigurations: Boolean = false) {
        startedActivities--
        if (changingConfigurations) return
        if (startedActivities == 0 && minutes == OFF) stop() else sync()
    }

    fun configure(value: Int) {
        require(value >= UNLIMITED)
        if (minutes == value) return
        minutes = value
        cancelExpiry()
        sync(refresh = true)
    }

    fun connected(value: Boolean) {
        connected = value
        sync()
    }

    fun sync(refresh: Boolean = false) {
        if (!connected || minutes == OFF) {
            cancelExpiry()
            if (token != null && pendingServiceStarts == 0) app.stopService(service)
            token = null
            serviceActive = false
        } else if (startedActivities > 0) {
            val enabled = notificationsEnabledNow()
            // Android drops notifications posted before the first permission grant.
            if (!refresh && token != null &&
                (enabled == notificationsEnabled || pendingNotificationStates.peekLast() == enabled)) return
            if (token == null) token = UUID.randomUUID().toString()
            try {
                pendingServiceStarts++
                pendingNotificationStates.addLast(enabled)
                startForegroundService(service)
            } catch (_: IllegalStateException) {
                startRequestFailed()
            } catch (_: SecurityException) {
                startRequestFailed()
            }
        } else if (minutes > 0 && deadline == 0L) {
            val delay = minutes * 60_000L
            deadline = SystemClock.elapsedRealtime() + delay
            // The handler runs promptly while awake. The alarm includes time asleep.
            main.postDelayed(timeout, delay)
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, action(EXPIRE))
        }
    }

    fun failed(): Boolean {
        pendingServiceStarts = (pendingServiceStarts - 1).coerceAtLeast(0)
        pendingNotificationStates.pollFirst()
        val keepActiveService = serviceActive && token != null
        if (!keepActiveService) {
            token = null
            serviceActive = false
        }
        report("Android couldn't keep the terminal running in the background.")
        return !keepActiveService
    }

    fun startRequestFailed() {
        pendingServiceStarts = (pendingServiceStarts - 1).coerceAtLeast(0)
        pendingNotificationStates.pollLast()
        if (!serviceActive && pendingServiceStarts == 0) token = null
        report("Android couldn't keep the terminal running in the background.")
    }

    fun serviceStarted(): Boolean {
        pendingServiceStarts = (pendingServiceStarts - 1).coerceAtLeast(0)
        val requestedNotificationsEnabled = pendingNotificationStates.pollFirst()
        serviceActive = running
        if (serviceActive && requestedNotificationsEnabled != null) {
            notificationsEnabled = requestedNotificationsEnabled
        }
        return !serviceActive
    }

    private fun cancelExpiry() {
        if (deadline == 0L) return
        deadline = 0L
        main.removeCallbacks(timeout)
        alarms.cancel(action(EXPIRE))
    }

    private fun checkExpiry() {
        if (deadline != 0L && SystemClock.elapsedRealtime() >= deadline) stop()
    }

    private fun stop() {
        connected(false)
        disconnect()
    }

    fun receive(intent: Intent) {
        when (intent.action) {
            EXPIRE -> checkExpiry()
            DISCONNECT -> if (token != null && intent.data?.schemeSpecificPart == token) stop()
        }
    }

    fun disconnectAction() = action(DISCONNECT)

    private fun action(name: String): PendingIntent {
        val intent = Intent(app, SessionAction::class.java).setAction(name)
        if (name == DISCONNECT) {
            intent.data = android.net.Uri.fromParts("chouterm", token.orEmpty(), null)
        }
        return PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val DEFAULT_MINUTES = 90
        const val UNLIMITED = -1
        const val OFF = 0
    }
}

internal fun backgroundDescription(minutes: Int) = when (minutes) {
    BackgroundSessions.OFF -> "Disconnect when you leave ChouTerm"
    BackgroundSessions.UNLIMITED -> "No background time limit"
    1 -> "Disconnects after 1 minute in the background"
    else -> "Disconnects after $minutes minutes in the background"
}

class SessionAction : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as ChouTermApp).sessions.receive(intent)
    }
}

class SessionService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sessions = (application as ChouTermApp).sessions
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Terminal sessions", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_terminal_session)
            .setContentTitle("ChouTerm sessions")
            .setContentText(sessions.description)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, "Disconnect", sessions.disconnectAction()).build())
        if (Build.VERSION.SDK_INT >= 31) notification.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        try {
            startForeground(1, notification.build())
            val stopAfterStart = sessions.serviceStarted()
            // The last shell can close while Android is delivering the start request.
            if (stopAfterStart) stopSelf(startId)
        } catch (_: IllegalStateException) {
            if (sessions.failed()) stopSelf(startId)
        } catch (_: SecurityException) {
            if (sessions.failed()) stopSelf(startId)
        }
        return START_NOT_STICKY
    }
}
