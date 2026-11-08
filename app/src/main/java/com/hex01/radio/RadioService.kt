package com.hex01.radio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class RadioState(
    val station: StationStatus = StationStatus.CHECKING,
    val track: Track = Track(),
    val active: Boolean = false,
    val playing: Boolean = false,
    val message: String = "ready",
    val volume: Int = 80,
    val muted: Boolean = false
)

@UnstableApi
class RadioService : Service() {
    companion object {
        const val PLAY = "com.hex01.radio.PLAY"
        const val STOP = "com.hex01.radio.STOP"
        private const val CHANNEL = "radio_playback"
        private const val NOTIFICATION = 1
    }

    inner class LocalBinder : Binder() {
        val service: RadioService get() = this@RadioService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(RadioState())
    val state = mutableState.asStateFlow()
    private val repository = StationRepository()
    private val pollMutex = Mutex()
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private lateinit var notifications: NotificationManager
    private var pollJob: Job? = null
    private var retryJob: Job? = null
    private var wantsPlayback = false
    private var foreground = false
    private var retryCount = 0
    private var lastPosition = 0L
    private var lastProgress = 0L
    private var stableSince = 0L

    override fun onCreate() {
        super.onCreate()
        val preferences = getSharedPreferences("player", MODE_PRIVATE)
        mutableState.value = RadioState(
            volume = preferences.getInt("volume", 80).coerceIn(0, 100),
            muted = preferences.getBoolean("muted", false)
        )
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
        session = MediaSession(this, "0hex01 RADIO").apply {
            setSessionActivity(activityIntent())
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    startForegroundService(Intent(this@RadioService, RadioService::class.java).setAction(PLAY))
                }
                // Live radio pauses by dropping the connection; Play always returns to the live edge.
                override fun onPause() = stopPlayback("stopped")
                override fun onStop() = stopPlayback("stopped")
            })
        }
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("0hex01-Radio-Android/1.0")
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        applyVolume()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!wantsPlayback) return
                when (playbackState) {
                    Player.STATE_IDLE -> Unit
                    Player.STATE_BUFFERING -> publish(message = "buffering…")
                    Player.STATE_READY -> publish(message = if (player.isPlaying) "live" else "waiting for audio focus")
                    Player.STATE_ENDED -> scheduleRetry()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                stableSince = if (isPlaying) SystemClock.elapsedRealtime() else 0L
                if (wantsPlayback) publish(message = when {
                    isPlaying -> "live"
                    player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ->
                        "waiting for audio focus"
                    else -> state.value.message
                })
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && wantsPlayback &&
                    (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
                ) {
                    stopPlayback("paused — press play to rejoin live")
                }
            }

            override fun onPlayerError(error: PlaybackException) = scheduleRetry()
        })
        refresh()
        scope.launch {
            while (isActive) {
                delay(2_000)
                if (!wantsPlayback || retryJob?.isActive == true) continue
                val now = SystemClock.elapsedRealtime()
                if (player.currentPosition != lastPosition ||
                    player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
                ) {
                    lastPosition = player.currentPosition
                    lastProgress = now
                } else if (now - lastProgress > 20_000) {
                    scheduleRetry()
                }
                // Reset the retry budget only after sustained playback, not a brief burst of stale audio.
                if (stableSince != 0L && now - stableSince > 30_000) retryCount = 0
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            PLAY -> {
                // Must promote immediately, even if the station went offline between tap and delivery.
                enterForeground()
                if (state.value.station == StationStatus.OFFLINE) stopPlayback("stream is offline")
                else if (!wantsPlayback) {
                    wantsPlayback = true
                    retryCount = 0
                    connect()
                }
            }
            STOP -> stopPlayback("stopped")
        }
        return START_NOT_STICKY
    }

    fun refresh() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                pollMutex.withLock {
                    val station = try {
                        withContext(Dispatchers.IO) { repository.status() }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        StationStatus.UNKNOWN
                    }
                    mutableState.value = state.value.copy(station = station)
                    if (station == StationStatus.OFFLINE) {
                        if (wantsPlayback) stopPlayback("stream went offline")
                        mutableState.value = state.value.copy(track = Track())
                    } else if (station == StationStatus.LIVE) {
                        val track = try {
                            withContext(Dispatchers.IO) { repository.track() }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Track()
                        }
                        mutableState.value = state.value.copy(track = track)
                    }
                    publish()
                }
                delay(5_000)
            }
        }
    }

    fun setVolume(volume: Int) {
        mutableState.value = state.value.copy(volume = volume.coerceIn(0, 100), muted = false)
        saveVolume()
    }

    fun toggleMute() {
        mutableState.value = state.value.copy(muted = !state.value.muted)
        saveVolume()
    }

    private fun saveVolume() {
        applyVolume()
        getSharedPreferences("player", MODE_PRIVATE).edit()
            .putInt("volume", state.value.volume).putBoolean("muted", state.value.muted).apply()
    }

    private fun applyVolume() {
        player.volume = if (state.value.muted) 0f else state.value.volume / 100f
    }

    private fun connect() {
        if (!wantsPlayback) return
        lastPosition = 0L
        lastProgress = SystemClock.elapsedRealtime()
        stableSince = 0L
        // Never resume an old MP3 buffer after Stop or a failed tunnel connection.
        player.stop()
        player.clearMediaItems()
        player.setMediaItem(
            MediaItem.Builder()
                .setUri("${StationProtocol.STREAM}?t=${System.currentTimeMillis()}")
                .setMimeType("audio/mpeg")
                .build()
        )
        publish(message = "connecting…")
        player.prepare()
        player.play()
    }

    private fun scheduleRetry() {
        if (!wantsPlayback || retryJob?.isActive == true) return
        if (state.value.station == StationStatus.OFFLINE) {
            stopPlayback("stream went offline")
            return
        }
        val wait = StationProtocol.retryDelay(++retryCount)
        if (wait == null) {
            stopPlayback("couldn’t connect — check your connection and press play")
            return
        }
        player.stop()
        player.clearMediaItems()
        publish(message = "reconnecting… ($retryCount/3)")
        retryJob = scope.launch {
            delay(wait)
            retryJob = null
            if (wantsPlayback) connect()
        }
    }

    fun stopPlayback(message: String = "stopped") {
        wantsPlayback = false
        retryJob?.cancel()
        retryJob = null
        player.stop()
        player.clearMediaItems()
        publish(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    // MediaStyle notifications with a MediaSession token are exempt from POST_NOTIFICATIONS.
    @SuppressLint("NotificationPermission")
    private fun publish(message: String = state.value.message) {
        mutableState.value = state.value.copy(
            active = wantsPlayback, playing = wantsPlayback && player.isPlaying, message = message
        )
        val current = state.value
        session.isActive = current.active
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_STOP or PlaybackState.ACTION_PLAY_PAUSE)
                .setState(
                    when {
                        !current.active -> PlaybackState.STATE_STOPPED
                        current.playing -> PlaybackState.STATE_PLAYING
                        else -> PlaybackState.STATE_BUFFERING
                    },
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (current.playing) 1f else 0f
                ).build()
        )
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, current.track.title.ifBlank { getString(R.string.app_name) })
                .putString(MediaMetadata.METADATA_KEY_ARTIST, current.track.artist.ifBlank { "0hex01 RADIO" })
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, current.track.artwork)
                .build()
        )
        if (foreground) notifications.notify(NOTIFICATION, notification())
    }

    private fun activityIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun notification(): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RadioService::class.java).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_radio)
            .setContentTitle(state.value.track.display.ifBlank { getString(R.string.app_name) })
            .setContentText(state.value.message)
            .setLargeIcon(state.value.track.artwork)
            .setContentIntent(activityIntent())
            .setDeleteIntent(stop)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(wantsPlayback)
            .addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stop),
                "Stop", stop
            ).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0))
            .build()
    }

    private fun enterForeground() {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION, notification())
        }
        foreground = true
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!wantsPlayback) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        player.release()
        session.release()
        super.onDestroy()
    }
}
