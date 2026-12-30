package com.chmouel.chouterm

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal enum class AlertSource {
    Agent,
    Terminal,
}

internal sealed interface AlertTarget {
    val sessionId: Long

    data class Shell(override val sessionId: Long) : AlertTarget
    data class HerdrPane(
        override val sessionId: Long,
        val terminal: String,
        val created: Long,
    ) : AlertTarget
}

internal data class TerminalAlert(
    val id: Long,
    val source: AlertSource,
    val target: AlertTarget,
    val sourceLabel: String,
    val title: String,
    val message: String,
    val accentIndex: Int,
)

internal const val AGENT_ALERT_CHANNEL = "agent_alerts"
internal const val TERMINAL_ALERT_CHANNEL = "terminal_alerts"
internal const val ACTION_OPEN_ALERT = "com.chmouel.chouterm.OPEN_ALERT"
internal const val EXTRA_SESSION_ID = "alert_session_id"
internal const val EXTRA_TERMINAL = "alert_terminal"
internal const val EXTRA_CREATED = "alert_created"

internal const val POPUP_TIMEOUT_MS = 5_000L
private const val MAX_POSTED_ALERTS = 16
private const val MAX_SOURCE_CHARS = 80
private const val MAX_TITLE_CHARS = 80
private const val MAX_MESSAGE_CHARS = 240
private const val NOTIFICATION_ID_BASE = 1000
private val alertIntentToken = UUID.randomUUID().toString()

internal fun sanitizeAlertText(raw: String, maxChars: Int): String {
    if (raw.isEmpty() || maxChars <= 0) return ""
    val out = StringBuilder(minOf(raw.length, maxChars))
    var pendingSpace = false
    var i = 0
    while (i < raw.length && out.length < maxChars) {
        val cp = raw.codePointAt(i)
        i += Character.charCount(cp)
        if (Character.getType(cp) == Character.FORMAT.toInt()) continue
        if (cp == '\r'.code || cp == '\n'.code || cp == '\t'.code || Character.isWhitespace(cp)) {
            if (out.isNotEmpty()) pendingSpace = true
            continue
        }
        if (Character.isISOControl(cp)) continue
        val chars = Character.toChars(cp)
        val need = chars.size + if (pendingSpace) 1 else 0
        if (out.length + need > maxChars) break
        if (pendingSpace) {
            out.append(' ')
            pendingSpace = false
        }
        out.append(chars)
    }
    return out.toString()
}

internal fun decodeOscNotifications(json: String?): List<Pair<String, String>> {
    if (json.isNullOrEmpty()) return emptyList()
    return try {
        val array = JSONArray(json)
        List(array.length()) { index ->
            val item = array.getJSONObject(index)
            item.optString("title") to item.optString("body")
        }
    } catch (_: Exception) {
        emptyList()
    }
}

internal class OscRateLimiter(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val windowMs: Long = 5_000L,
    private val maxPerWindow: Int = 3,
    private val duplicateCooldownMs: Long = 1_500L,
    private val maxTargets: Int = 64,
) {
    private data class Bucket(
        val timestamps: ArrayDeque<Long> = ArrayDeque(),
        var lastMessage: String = "",
        var lastMessageAt: Long = Long.MIN_VALUE,
    )

    private val buckets = LinkedHashMap<AlertTarget, Bucket>()

    fun allow(target: AlertTarget, title: String, message: String): Boolean {
        val now = clock()
        val bucket = buckets.remove(target) ?: Bucket()
        while (bucket.timestamps.isNotEmpty() && now - bucket.timestamps.first() >= windowMs) {
            bucket.timestamps.removeFirst()
        }
        val key = "$title\u0000$message"
        val duplicate = bucket.lastMessage == key &&
            bucket.lastMessageAt != Long.MIN_VALUE &&
            now - bucket.lastMessageAt < duplicateCooldownMs
        val allowed = !duplicate && bucket.timestamps.size < maxPerWindow
        if (allowed) {
            bucket.timestamps.addLast(now)
            bucket.lastMessage = key
            bucket.lastMessageAt = now
        }
        buckets[target] = bucket
        while (buckets.size > maxTargets) {
            val oldest = buckets.keys.first()
            buckets.remove(oldest)
        }
        return allowed
    }

    fun clearSession(sessionId: Long) {
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().key.sessionId == sessionId) iterator.remove()
        }
    }
}

internal interface SystemAlertPoster {
    fun post(notificationId: Int, alert: TerminalAlert): Boolean
    fun cancel(notificationId: Int)
}

internal fun createAlertIntent(app: Application, alert: TerminalAlert): Intent {
    val intent = Intent(app, MainActivity::class.java)
        .setAction(ACTION_OPEN_ALERT)
        .setData(Uri.fromParts("chouterm-alert", "$alertIntentToken/${alert.id}", null))
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        .putExtra(EXTRA_SESSION_ID, alert.target.sessionId)
    if (alert.target is AlertTarget.HerdrPane) {
        intent.putExtra(EXTRA_TERMINAL, alert.target.terminal)
        intent.putExtra(EXTRA_CREATED, alert.target.created)
    }
    return intent
}

internal fun parseAlertIntent(intent: Intent?): AlertTarget? {
    if (intent?.action != ACTION_OPEN_ALERT) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    val data = intent.data ?: return null
    if (data.scheme != "chouterm-alert") return null
    val part = data.schemeSpecificPart ?: return null
    if (!part.startsWith("$alertIntentToken/")) return null
    return try {
        val sessionId = intent.getLongExtra(EXTRA_SESSION_ID, 0L)
        if (sessionId <= 0L) return null
        val terminal = intent.getStringExtra(EXTRA_TERMINAL)
        if (!terminal.isNullOrEmpty()) {
            AlertTarget.HerdrPane(sessionId, terminal, intent.getLongExtra(EXTRA_CREATED, 0L))
        } else {
            AlertTarget.Shell(sessionId)
        }
    } catch (_: RuntimeException) {
        null
    }
}

internal class AndroidAlertPoster(private val app: Application) : SystemAlertPoster {
    private var channelsCreated = false

    private fun ensureChannels(manager: NotificationManager) {
        if (channelsCreated) return
        val agent = NotificationChannel(
            AGENT_ALERT_CHANNEL,
            "Agent alerts",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val terminal = NotificationChannel(
            TERMINAL_ALERT_CHANNEL,
            "Terminal alerts",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(agent)
        manager.createNotificationChannel(terminal)
        channelsCreated = true
    }

    private fun canPost(manager: NotificationManager): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    override fun post(notificationId: Int, alert: TerminalAlert): Boolean {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        ensureChannels(manager)
        if (!canPost(manager)) return false
        val channelId = when (alert.source) {
            AlertSource.Agent -> AGENT_ALERT_CHANNEL
            AlertSource.Terminal -> TERMINAL_ALERT_CHANNEL
        }
        val open = PendingIntent.getActivity(
            app,
            notificationId,
            createAlertIntent(app, alert),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val publicText = when (alert.source) {
            AlertSource.Agent -> "Agent alert"
            AlertSource.Terminal -> "Terminal notification"
        }
        val publicVersion = Notification.Builder(app, channelId)
            .setSmallIcon(R.drawable.ic_terminal_session)
            .setContentTitle("ChouTerm")
            .setContentText(publicText)
            .setCategory(Notification.CATEGORY_STATUS)
            .build()
        val contentTitle = if (alert.title.isNotEmpty()) {
            "${alert.sourceLabel} · ${alert.title}"
        } else {
            alert.sourceLabel
        }
        val notification = Notification.Builder(app, channelId)
            .setSmallIcon(R.drawable.ic_terminal_session)
            .setContentTitle(contentTitle)
            .setContentText(alert.message)
            .setStyle(Notification.BigTextStyle().bigText(alert.message))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setCategory(Notification.CATEGORY_STATUS)
            .build()
        return try {
            manager.notify(notificationId, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    override fun cancel(notificationId: Int) {
        app.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
    }
}

internal class NotificationDispatcher(
    private val isSessionConnected: (Long) -> Boolean,
    private val isTargetVisible: (AlertTarget) -> Boolean,
    private val poster: SystemAlertPoster,
    clock: () -> Long = SystemClock::elapsedRealtime,
    private val scheduleDismiss: (Long, Runnable) -> Unit = defaultScheduler(),
    private val cancelDismiss: (Runnable) -> Unit = defaultCanceller(),
) {
    private data class PostedAlert(val notificationId: Int, val target: AlertTarget)

    private val ids = AtomicLong()
    private val rateLimiter = OscRateLimiter(clock)
    private val posted = ArrayDeque<PostedAlert>()
    private var nextNotificationId = NOTIFICATION_ID_BASE
    private var dismissRunnable: Runnable? = null

    var foreground: Boolean = false
        private set

    val popup = MutableStateFlow<TerminalAlert?>(null)

    fun setForeground(value: Boolean) {
        foreground = value
    }

    fun dispatch(
        source: AlertSource,
        target: AlertTarget,
        sourceLabel: String,
        title: String,
        message: String,
        accentIndex: Int = 0,
    ): TerminalAlert? {
        if (!isSessionConnected(target.sessionId)) return null
        val cleanSource = sanitizeAlertText(sourceLabel, MAX_SOURCE_CHARS).ifEmpty { "ChouTerm" }
        val rawTitle = sanitizeAlertText(title, MAX_TITLE_CHARS)
        val rawMessage = sanitizeAlertText(message, MAX_MESSAGE_CHARS)
        val cleanMessage = rawMessage.ifEmpty { rawTitle }
        val cleanTitle = if (rawMessage.isEmpty() || rawTitle == rawMessage) "" else rawTitle
        if (cleanMessage.isEmpty()) return null
        if (foreground && isTargetVisible(target)) {
            return null
        }
        if (source == AlertSource.Terminal && !rateLimiter.allow(target, cleanTitle, cleanMessage)) {
            return null
        }
        val alert = TerminalAlert(
            id = ids.incrementAndGet(),
            source = source,
            target = target,
            sourceLabel = cleanSource,
            title = cleanTitle,
            message = cleanMessage,
            accentIndex = accentIndex,
        )
        if (foreground) {
            showPopup(alert)
        } else {
            val notificationId = nextNotificationId++
            if (!poster.post(notificationId, alert)) return null
            posted.addLast(PostedAlert(notificationId, target))
            while (posted.size > MAX_POSTED_ALERTS) {
                poster.cancel(posted.removeFirst().notificationId)
            }
        }
        return alert
    }

    private fun showPopup(alert: TerminalAlert) {
        dismissRunnable?.let(cancelDismiss)
        popup.value = alert
        val task = Runnable {
            if (popup.value?.id == alert.id) {
                popup.value = null
            }
        }
        dismissRunnable = task
        scheduleDismiss(POPUP_TIMEOUT_MS, task)
    }

    fun dismissPopup(id: Long? = null) {
        if (id != null && popup.value?.id != id) return
        dismissRunnable?.let(cancelDismiss)
        dismissRunnable = null
        popup.value = null
    }

    fun clearTarget(target: AlertTarget) {
        if (popup.value?.target == target) dismissPopup()
        val iterator = posted.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.target == target) {
                poster.cancel(item.notificationId)
                iterator.remove()
            }
        }
    }

    fun discardSession(sessionId: Long) {
        rateLimiter.clearSession(sessionId)
        if (popup.value?.target?.sessionId == sessionId) dismissPopup()
        val iterator = posted.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.target.sessionId == sessionId) {
                poster.cancel(item.notificationId)
                iterator.remove()
            }
        }
    }

    companion object {
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private fun defaultScheduler(): (Long, Runnable) -> Unit = { delayMs, task ->
            main.postDelayed(task, delayMs)
        }
        private fun defaultCanceller(): (Runnable) -> Unit = { task ->
            main.removeCallbacks(task)
        }
    }
}
