package com.sportandroid.timer

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil

object TimerRuntime {
    data class State(
        val isRunning: Boolean = false,
        val intervalSeconds: Int = 30,
        val remainingSeconds: Int = 30,
        val totalRemainingMinutes: Int = 30,
        val isExpired: Boolean = false
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun update(state: State) {
        _state.value = state
    }
}

/**
 * Foreground service that keeps the interval timer alive with the screen off.
 *
 * Sleep strategy:
 *  - The activity holds the screen on while this timer is running, so a workout
 *    sitting next to the phone does not get dimmed or suspended.
 *  - PARTIAL_WAKE_LOCK keeps the CPU up for the session when the user does lock the phone.
 *  - AlarmManager.setAlarmClock wakes the process at the next beep. Doze and battery
 *    saver defer coroutine delays and ordinary exact alarms; alarm-clock alarms still fire.
 *  - The alarm is left armed if the system kills the service, and it starts us again.
 */
class TimerForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.sportandroid.timer.action.START"
        const val ACTION_STOP = "com.sportandroid.timer.action.STOP"
        const val ACTION_TICK = "com.sportandroid.timer.action.TICK"

        const val EXTRA_INTERVAL_SECONDS = "interval_seconds"
        const val EXTRA_TOTAL_MINUTES = "total_minutes"
        const val EXTRA_CHANGE_DELAY_SECONDS = "change_delay_seconds"
        const val EXTRA_SOUND_URI = "sound_uri"
        const val EXTRA_FROM_ALARM = "from_alarm"

        private const val CHANNEL_ID = "timer_running"
        private const val NOTIFICATION_ID = 1001
        private const val BEEP_NOTIFICATION_ID = 1002
        private const val TIMER_PREFERENCES = "active_timer"
        private const val PREF_INTERVAL_SECONDS = "interval_seconds"
        private const val PREF_TOTAL_MINUTES = "total_minutes"
        private const val PREF_CHANGE_DELAY_SECONDS = "change_delay_seconds"
        private const val PREF_SOUND_URI = "sound_uri"
        private const val PREF_DEADLINE = "deadline_elapsed_realtime"
        private const val PREF_INTERVAL_DEADLINE = "interval_deadline_elapsed_realtime"
        private const val PREF_IS_CHANGE_DELAY = "is_change_delay"
        private const val PREF_IS_EXPIRED = "is_expired"
        private const val PREF_RUNNING = "is_running"

        private const val ALARM_REQUEST_CODE = 2001
        private const val ALARM_SHOW_REQUEST_CODE = 2002
        private const val TAG = "TimerForegroundService"
        private const val WAKE_LOCK_TIMEOUT_MS = 3 * 60 * 60 * 1000L

        fun startIntent(
            context: Context,
            intervalSeconds: Int,
            totalMinutes: Int,
            changeDelaySeconds: Int,
            soundUri: Uri
        ): Intent =
            Intent(context, TimerForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_INTERVAL_SECONDS, intervalSeconds)
                putExtra(EXTRA_TOTAL_MINUTES, totalMinutes)
                putExtra(EXTRA_CHANGE_DELAY_SECONDS, changeDelaySeconds)
                putExtra(EXTRA_SOUND_URI, soundUri.toString())
            }

        fun stopIntent(context: Context): Intent =
            Intent(context, TimerForegroundService::class.java).apply {
                action = ACTION_STOP
            }

        fun isRunning(context: Context): Boolean =
            context.getSharedPreferences(TIMER_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(PREF_RUNNING, false)

        private fun tickIntent(context: Context, fromAlarm: Boolean): Intent =
            Intent(context, TimerForegroundService::class.java).apply {
                action = ACTION_TICK
                if (fromAlarm) putExtra(EXTRA_FROM_ALARM, true)
            }
    }

    private sealed interface Beep {
        val uri: Uri

        data class Once(override val uri: Uri) : Beep
        data class Triple(override val uri: Uri) : Beep
    }

    private data class Advance(
        val beep: Beep?,
        val delayUntilNextMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tickLock = Any()

    private var tickerJob: Job? = null
    private var tripleJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var player: MediaPlayer? = null
    private var currentRingtone: Ringtone? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var mediaSession: MediaSession? = null
    private var scheduledTriggerElapsed: Long = 0L
    private var playbackGeneration: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val fromAlarm = intent?.getBooleanExtra(EXTRA_FROM_ALARM, false) == true
        if (fromAlarm) {
            // This alarm already fired. Arm the following one even if the deadline is unchanged.
            scheduledTriggerElapsed = 0L
        }

        if (action == ACTION_STOP) {
            stopTimer()
            return START_NOT_STICKY
        }

        val running = prefs().getBoolean(PREF_RUNNING, false)
        if (action != ACTION_START && !running) {
            if (fromAlarm || action == null) {
                // A foreground start must call startForeground before it exits.
                enterForeground(placeholderNotification())
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        when (action) {
            ACTION_START -> startTimer(
                intervalSeconds = intent?.getIntExtra(EXTRA_INTERVAL_SECONDS, 30) ?: 30,
                totalMinutes = intent?.getIntExtra(EXTRA_TOTAL_MINUTES, 30) ?: 30,
                changeDelaySeconds = intent?.getIntExtra(EXTRA_CHANGE_DELAY_SECONDS, 0) ?: 0,
                soundUri = intent?.getStringExtra(EXTRA_SOUND_URI)?.let(Uri::parse)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            )
            else -> {
                acquireWakeLock()
                ensureMediaSession()
                if (tickerJob?.isActive != true) startTickerLoop() else processTick()
            }
        }
        return START_STICKY
    }

    private fun prefs(): SharedPreferences =
        getSharedPreferences(TIMER_PREFERENCES, Context.MODE_PRIVATE)

    private fun startTimer(
        intervalSeconds: Int,
        totalMinutes: Int,
        changeDelaySeconds: Int,
        soundUri: Uri
    ) {
        tickerJob?.cancel()
        tripleJob?.cancel()
        cancelAlarm()

        val now = SystemClock.elapsedRealtime()
        val deadline = now + totalMinutes * 60_000L
        val intervalDeadline = now + intervalSeconds * 1000L

        prefs().edit()
            .putBoolean(PREF_RUNNING, true)
            .putInt(PREF_INTERVAL_SECONDS, intervalSeconds)
            .putInt(PREF_TOTAL_MINUTES, totalMinutes)
            .putInt(PREF_CHANGE_DELAY_SECONDS, changeDelaySeconds)
            .putString(PREF_SOUND_URI, soundUri.toString())
            .putLong(PREF_DEADLINE, deadline)
            .putLong(PREF_INTERVAL_DEADLINE, intervalDeadline)
            .putBoolean(PREF_IS_CHANGE_DELAY, false)
            .putBoolean(PREF_IS_EXPIRED, false)
            .commit()

        acquireWakeLock()
        ensureMediaSession()
        startTickerLoop()
    }

    private fun startTickerLoop() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive && prefs().getBoolean(PREF_RUNNING, false)) {
                processTick()
                delay(1_000L)
            }
        }
    }

    private fun processTick() {
        val advance = synchronized(tickLock) { advanceState() } ?: return
        acquireWakeLock()
        publishStateAndNotification()
        scheduleAlarmClock(advance.delayUntilNextMs)
        when (val beep = advance.beep) {
            is Beep.Once -> playBeep(beep.uri)
            is Beep.Triple -> startTripleBeep(beep.uri)
            null -> Unit
        }
    }

    /**
     * Moves phase deadlines forward to [now].
     * A late wake beeps once and keeps the original phase grid, so the interval does not drift.
     */
    private fun advanceState(): Advance? {
        val preferences = prefs()
        if (!preferences.getBoolean(PREF_RUNNING, false)) return null

        val intervalSeconds = preferences.getInt(PREF_INTERVAL_SECONDS, 30)
        val changeDelaySeconds = preferences.getInt(PREF_CHANGE_DELAY_SECONDS, 0)
        val soundUri = preferences.getString(PREF_SOUND_URI, null)?.let(Uri::parse)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val sessionDeadline = preferences.getLong(PREF_DEADLINE, 0L)
        var intervalDeadline = preferences.getLong(PREF_INTERVAL_DEADLINE, 0L)
        var isChangeDelay = preferences.getBoolean(PREF_IS_CHANGE_DELAY, false)
        var isExpired = preferences.getBoolean(PREF_IS_EXPIRED, false)
        val now = SystemClock.elapsedRealtime()
        val intervalMs = intervalSeconds.coerceAtLeast(1) * 1000L
        val changeMs = changeDelaySeconds.coerceAtLeast(0) * 1000L

        var beep: Beep? = null

        if (now >= sessionDeadline) {
            isExpired = true
            if (now >= intervalDeadline) {
                beep = Beep.Triple(soundUri)
                val overdue = (now - intervalDeadline).coerceAtLeast(0L)
                val steps = overdue / intervalMs + 1
                intervalDeadline += steps * intervalMs
                isChangeDelay = false
            }
        } else {
            var crossedBeep = false
            var guard = 0
            while (now >= intervalDeadline && guard++ < 10_000) {
                if (isChangeDelay) {
                    isChangeDelay = false
                    intervalDeadline += intervalMs
                } else {
                    crossedBeep = true
                    if (changeMs > 0L) {
                        isChangeDelay = true
                        intervalDeadline += changeMs
                    } else {
                        intervalDeadline += intervalMs
                    }
                }
            }
            if (crossedBeep) beep = Beep.Once(soundUri)
        }

        if (intervalDeadline <= now) {
            intervalDeadline = now + intervalMs
        }

        preferences.edit()
            .putLong(PREF_INTERVAL_DEADLINE, intervalDeadline)
            .putBoolean(PREF_IS_CHANGE_DELAY, isChangeDelay)
            .putBoolean(PREF_IS_EXPIRED, isExpired)
            .commit()

        val delayUntilNextMs = (intervalDeadline - now).coerceIn(500L, WAKE_LOCK_TIMEOUT_MS)
        return Advance(beep, delayUntilNextMs)
    }

    private fun publishStateAndNotification() {
        val preferences = prefs()
        if (!preferences.getBoolean(PREF_RUNNING, false)) return

        val intervalSeconds = preferences.getInt(PREF_INTERVAL_SECONDS, 30)
        val deadline = preferences.getLong(PREF_DEADLINE, 0L)
        val intervalDeadline = preferences.getLong(PREF_INTERVAL_DEADLINE, 0L)
        val isExpired = preferences.getBoolean(PREF_IS_EXPIRED, false)
        val now = SystemClock.elapsedRealtime()

        val totalRemainingSeconds =
            ((deadline - now).coerceAtLeast(0L) / 1000L).toInt()
        val intervalRemaining = ceil(
            (intervalDeadline - now).coerceAtLeast(0L) / 1000.0
        ).toInt()
        val totalRemainingMinutes = ceil(totalRemainingSeconds / 60.0).toInt()

        TimerRuntime.update(
            TimerRuntime.State(
                isRunning = true,
                intervalSeconds = intervalSeconds,
                remainingSeconds = if (isExpired) 0 else intervalRemaining,
                totalRemainingMinutes = if (isExpired) 0 else totalRemainingMinutes,
                isExpired = isExpired
            )
        )

        enterForeground(
            buildNotification(
                intervalDisplaySeconds = if (isExpired) intervalSeconds else intervalRemaining,
                totalRemainingMinutes = if (isExpired) 0 else totalRemainingMinutes,
                isExpired = isExpired
            )
        )
    }

    private fun stopTimer() {
        playbackGeneration++
        mainHandler.removeCallbacksAndMessages(null)
        tickerJob?.cancel()
        tickerJob = null
        tripleJob?.cancel()
        tripleJob = null
        cancelAlarm()
        stopPlayback()
        getSystemService(NotificationManager::class.java).cancel(BEEP_NOTIFICATION_ID)
        prefs().edit().clear().commit()
        TimerRuntime.update(TimerRuntime.State())
        releaseWakeLock()
        releaseMediaSession()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun scheduleAlarmClock(delayMs: Long) {
        val safeDelay = delayMs.coerceIn(500L, WAKE_LOCK_TIMEOUT_MS)
        val triggerElapsed = SystemClock.elapsedRealtime() + safeDelay
        if (abs(triggerElapsed - scheduledTriggerElapsed) < 400L) return
        scheduledTriggerElapsed = triggerElapsed

        val alarmManager = getSystemService(AlarmManager::class.java)
        val operation = alarmPendingIntent()
        val show = PendingIntent.getActivity(
            this,
            ALARM_SHOW_REQUEST_CODE,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val triggerRtc = System.currentTimeMillis() + safeDelay
        try {
            alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerRtc, show), operation)
            Log.i(TAG, "Armed alarm clock in ${safeDelay}ms")
            return
        } catch (security: SecurityException) {
            Log.w(TAG, "setAlarmClock not allowed", security)
        }

        try {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerElapsed,
                operation
            )
        } catch (security: SecurityException) {
            Log.w(TAG, "Exact alarm not allowed; using an inexact idle alarm", security)
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerElapsed,
                operation
            )
        }
    }

    private fun alarmPendingIntent(): PendingIntent =
        PendingIntent.getForegroundService(
            this,
            ALARM_REQUEST_CODE,
            tickIntent(this, fromAlarm = true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun cancelAlarm() {
        scheduledTriggerElapsed = 0L
        val alarmManager = getSystemService(AlarmManager::class.java)
        alarmManager.cancel(alarmPendingIntent())
    }

    private fun startTripleBeep(uri: Uri) {
        tripleJob?.cancel()
        playBeep(uri)
        val generation = playbackGeneration
        tripleJob = scope.launch {
            delay(700)
            if (generation != playbackGeneration) return@launch
            stopPlayback()
            delay(350)
            if (generation != playbackGeneration) return@launch
            playBeep(uri)
            delay(700)
            if (generation != playbackGeneration) return@launch
            stopPlayback()
            delay(350)
            if (generation != playbackGeneration) return@launch
            playBeep(uri)
            delay(900)
            if (generation != playbackGeneration) return@launch
            stopPlayback()
        }
    }

    private fun playBeep(uri: Uri) {
        val generation = playbackGeneration
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                if (generation == playbackGeneration) playBeep(uri)
            }
            return
        }
        if (generation != playbackGeneration) return

        acquireWakeLock()
        val fallback = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        if (tryPlay(uri)) return
        if (fallback != null && uri.toString() != fallback.toString() && tryPlay(fallback)) return
        postBeepNotification(fallback ?: uri)
    }

    private fun tryPlay(uri: Uri): Boolean {
        stopPlayback()
        val attributes = audibleAttributes()
        requestFocus(attributes)
        val mediaPlayer = MediaPlayer()
        try {
            mediaPlayer.setAudioAttributes(attributes)
            mediaPlayer.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            mediaPlayer.setDataSource(applicationContext, uri)
            mediaPlayer.setOnCompletionListener { finished ->
                if (player === finished) {
                    player = null
                    finished.release()
                    abandonFocus()
                }
            }
            mediaPlayer.prepare()
            mediaPlayer.setVolume(1f, 1f)
            mediaPlayer.start()
            player = mediaPlayer
            Log.i(TAG, "Playing interval beep")
            return true
        } catch (exception: Exception) {
            Log.w(TAG, "MediaPlayer failed for $uri", exception)
            try {
                mediaPlayer.release()
            } catch (_: Exception) {
                // Already released.
            }
            player = null
        }

        return try {
            val ringtone = RingtoneManager.getRingtone(this, uri) ?: return false
            ringtone.audioAttributes = attributes
            ringtone.play()
            currentRingtone = ringtone
            Log.i(TAG, "Playing interval beep via ringtone")
            true
        } catch (exception: Exception) {
            Log.w(TAG, "Ringtone failed for $uri", exception)
            abandonFocus()
            false
        }
    }

    private fun audibleAttributes(): AudioAttributes {
        val audioManager = getSystemService(AudioManager::class.java)
        val usage = when {
            audioManager.getStreamVolume(AudioManager.STREAM_ALARM) > 0 ->
                AudioAttributes.USAGE_ALARM
            audioManager.getStreamVolume(AudioManager.STREAM_NOTIFICATION) > 0 ->
                AudioAttributes.USAGE_NOTIFICATION
            else -> AudioAttributes.USAGE_MEDIA
        }
        return AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    private fun requestFocus(attributes: AudioAttributes) {
        val audioManager = getSystemService(AudioManager::class.java)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { }
            .build()
        audioFocusRequest = request
        audioManager.requestAudioFocus(request)
    }

    private fun abandonFocus() {
        val request = audioFocusRequest ?: return
        audioFocusRequest = null
        getSystemService(AudioManager::class.java).abandonAudioFocusRequest(request)
    }

    private fun stopPlayback() {
        player?.let { active ->
            player = null
            try {
                if (active.isPlaying) active.stop()
            } catch (_: Exception) {
                // Already stopped.
            }
            try {
                active.release()
            } catch (_: Exception) {
                // Already released.
            }
        }
        currentRingtone?.stop()
        currentRingtone = null
        abandonFocus()
    }

    private fun postBeepNotification(uri: Uri) {
        val manager = getSystemService(NotificationManager::class.java)
        val channelId = "timer_beep_${uri.toString().hashCode()}"
        if (manager.getNotificationChannel(channelId) == null) {
            val channel = NotificationChannel(
                channelId,
                "Interval beeps",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Plays when an interval reaches 0"
                setSound(uri, audibleAttributes())
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            manager.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Interval")
            .setContentText("Time is up")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setAutoCancel(true)
            .build()
        manager.notify(BEEP_NOTIFICATION_ID, notification)
        Log.i(TAG, "Posted beep notification")
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SportTimer::ForegroundTimer"
        ).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        } catch (_: RuntimeException) {
            // Already released.
        }
        wakeLock = null
    }

    private fun ensureMediaSession() {
        if (mediaSession != null) return
        try {
            mediaSession = MediaSession(this, "SportTimer").apply {
                setPlaybackState(
                    PlaybackState.Builder()
                        .setActions(PlaybackState.ACTION_STOP)
                        .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                        .build()
                )
                isActive = true
            }
        } catch (exception: Exception) {
            Log.w(TAG, "MediaSession unavailable", exception)
        }
    }

    private fun releaseMediaSession() {
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Exception) {
            // Already released.
        }
        mediaSession = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Interval timer",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows the running interval timer"
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun placeholderNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Sport Timer")
            .setContentText("Timer stopped")
            .build()

    private fun buildNotification(
        intervalDisplaySeconds: Int,
        totalRemainingMinutes: Int,
        isExpired: Boolean = false
    ): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(
                if (isExpired) "Timer expired — alarm repeating"
                else "Timer running — ${intervalDisplaySeconds}s left in interval"
            )
            .setContentText(
                if (isExpired) "Press STOP to silence"
                else "$totalRemainingMinutes min remaining"
            )
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.mipmap.ic_launcher, "STOP", stopPending)
            .build()
    }

    private fun enterForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        tickerJob?.cancel()
        tripleJob?.cancel()
        val stillRunning = prefs().getBoolean(PREF_RUNNING, false)
        if (!stillRunning) {
            cancelAlarm()
        } else {
            // The process is going away mid-session. Leave the alarm armed so the
            // next beep starts the service again. stopTimer() is what cancels it.
            Log.i(TAG, "Service destroyed while the timer is still running; alarm stays armed")
        }
        stopPlayback()
        releaseWakeLock()
        releaseMediaSession()
        scope.cancel()
        super.onDestroy()
    }
}
