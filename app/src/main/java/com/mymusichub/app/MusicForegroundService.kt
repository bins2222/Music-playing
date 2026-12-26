package com.mymusichub.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock

object MediaBridge {
    var onCommand: ((String) -> Unit)? = null
    var onSeekTo: ((Long) -> Unit)? = null
    var serviceInstance: MusicForegroundService? = null
    var lastTitle: String = "MyMusic Hub"
    var lastArtist: String = "음악 재생 대기 중"
    var lastPlaying: Boolean = false
    var lastPositionMs: Long = 0L
    var lastDurationMs: Long = 0L
}

class MusicForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "mymusichub_playback"
        const val NOTIF_ID = 1001
        const val ACTION_PREV = "com.mymusichub.app.ACTION_PREV"
        const val ACTION_TOGGLE = "com.mymusichub.app.ACTION_TOGGLE"
        const val ACTION_NEXT = "com.mymusichub.app.ACTION_NEXT"
        const val ACTION_REWIND_10 = "com.mymusichub.app.ACTION_REWIND_10"
        const val ACTION_RESTART = "com.mymusichub.app.ACTION_RESTART"
        const val ACTION_DISMISS = "com.mymusichub.app.ACTION_DISMISS"
        const val CUSTOM_REWIND_10 = "com.mymusichub.app.CUSTOM_REWIND_10"
        const val CUSTOM_RESTART = "com.mymusichub.app.CUSTOM_RESTART"
    }

    private var mediaSession: MediaSession? = null
    private var defaultArtwork: Bitmap? = null
    private var isInForeground: Boolean = false
    private var isDismissed: Boolean = false
    private var lastMetaSig: String = ""

    override fun onCreate() {
        super.onCreate()
        isDismissed = false
        MediaBridge.serviceInstance = this
        createChannel()
        defaultArtwork = try {
            BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
        } catch (_: Exception) {
            null
        }
        initMediaSession()
    }

    private fun initMediaSession() {
        val session = MediaSession(this, "MyMusicHubSession")
        session.setExtras(
            Bundle().apply {
                putBoolean("android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_PREVIOUS", true)
                putBoolean("android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_NEXT", true)
            }
        )
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                MediaBridge.onCommand?.invoke("play")
            }

            override fun onPause() {
                MediaBridge.onCommand?.invoke("pause")
            }

            override fun onStop() {
                handleDismissAndStop()
            }

            override fun onSkipToNext() {
                MediaBridge.onCommand?.invoke("next")
            }

            override fun onSkipToPrevious() {
                MediaBridge.onCommand?.invoke("prev")
            }

            override fun onRewind() {
                MediaBridge.onCommand?.invoke("rewind10")
            }

            override fun onFastForward() {
                MediaBridge.onCommand?.invoke("forward10")
            }

            override fun onSeekTo(pos: Long) {
                MediaBridge.onSeekTo?.invoke(pos)
            }

            override fun onCustomAction(action: String, extras: Bundle?) {
                when (action) {
                    CUSTOM_REWIND_10 -> MediaBridge.onCommand?.invoke("rewind10")
                    CUSTOM_RESTART -> MediaBridge.onCommand?.invoke("restart")
                }
            }
        })
        session.isActive = true
        mediaSession = session
        updateSessionMetadataAndState(forceMeta = true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PREV -> {
                if (!isDismissed) MediaBridge.onCommand?.invoke("prev")
                return START_STICKY
            }
            ACTION_TOGGLE -> {
                if (!isDismissed) MediaBridge.onCommand?.invoke("toggle")
                return START_STICKY
            }
            ACTION_NEXT -> {
                if (!isDismissed) MediaBridge.onCommand?.invoke("next")
                return START_STICKY
            }
            ACTION_REWIND_10 -> {
                if (!isDismissed) MediaBridge.onCommand?.invoke("rewind10")
                return START_STICKY
            }
            ACTION_RESTART -> {
                if (!isDismissed) MediaBridge.onCommand?.invoke("restart")
                return START_STICKY
            }
            ACTION_DISMISS -> {
                handleDismissAndStop()
                return START_NOT_STICKY
            }
        }

        isDismissed = false
        MediaBridge.serviceInstance = this
        val notification = buildNotification()
        if (!enterForeground(notification)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun detachForegroundKeepNotification() {
        if (!isInForeground) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_DETACH)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(false)
            }
            isInForeground = false
        } catch (_: Exception) {
        }
    }

    private fun enterForeground(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
            isInForeground = true
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun handleDismissAndStop() {
        if (isDismissed) return
        isDismissed = true
        if (MediaBridge.serviceInstance === this) {
            MediaBridge.serviceInstance = null
        }
        MediaBridge.lastPlaying = false
        MediaBridge.onCommand?.invoke("stop")
        try {
            mediaSession?.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                    .build()
            )
            mediaSession?.isActive = false
        } catch (_: Exception) {
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            isInForeground = false
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    fun refreshPositionOnly() {
        if (isDismissed) return
        try {
            val metaUpdated = updateSessionMetadataAndState(forceMeta = false)
            if (metaUpdated) {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIF_ID, buildNotification())
            }
        } catch (_: Exception) {
        }
    }

    fun refreshMedia() {
        if (isDismissed) return
        try {
            mediaSession?.isActive = true
            updateSessionMetadataAndState(forceMeta = true)
            val notification = buildNotification()
            if (MediaBridge.lastPlaying) {
                // Keep true foreground service alive while playing so Android never kills audio in background
                if (!isInForeground) {
                    if (!enterForeground(notification)) {
                        val nm = getSystemService(NotificationManager::class.java)
                        nm?.notify(NOTIF_ID, notification)
                    }
                } else {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIF_ID, notification)
                }
            } else {
                // When paused, detach foreground so notification can be swiped away cleanly on all Android versions
                detachForegroundKeepNotification()
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
        }
    }

    private fun updateSessionMetadataAndState(forceMeta: Boolean): Boolean {
        val session = mediaSession ?: return false
        val title = MediaBridge.lastTitle.ifBlank { "MyMusic Hub" }
        val artist = MediaBridge.lastArtist.ifBlank { "MyMusic Hub" }
        val playing = MediaBridge.lastPlaying
        val durationMs = MediaBridge.lastDurationMs
        val positionMs = if (durationMs > 0L) {
            MediaBridge.lastPositionMs.coerceIn(0L, durationMs)
        } else {
            MediaBridge.lastPositionMs.coerceAtLeast(0L)
        }

        val stateCode = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO

        val rewindCustom = PlaybackState.CustomAction.Builder(
            CUSTOM_REWIND_10,
            "10초 뒤로",
            android.R.drawable.ic_media_rew
        ).build()

        val restartCustom = PlaybackState.CustomAction.Builder(
            CUSTOM_RESTART,
            "처음으로",
            android.R.drawable.ic_menu_revert
        ).build()

        val playbackState = PlaybackState.Builder()
            .setActions(actions)
            .addCustomAction(rewindCustom)
            .addCustomAction(restartCustom)
            .setState(
                stateCode,
                positionMs,
                if (playing) 1f else 0f,
                SystemClock.elapsedRealtime()
            )
            .build()
        session.setPlaybackState(playbackState)

        val metaSig = "$title|||$artist|||$durationMs"
        if (forceMeta || metaSig != lastMetaSig) {
            lastMetaSig = metaSig
            val metaBuilder = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            if (durationMs > 0L) {
                metaBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            }
            defaultArtwork?.let { metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ART, it) }
            session.setMetadata(metaBuilder.build())
            return true
        }
        return false
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val i = Intent(this, MusicForegroundService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = MediaBridge.lastTitle.ifBlank { "MyMusic Hub" }
        val artist = MediaBridge.lastArtist.ifBlank { "음악 재생 대기 중" }
        val playing = MediaBridge.lastPlaying

        val rewindAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_rew),
            "-10초",
            actionPendingIntent(ACTION_REWIND_10, 5)
        ).build()

        val prevAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_previous),
            "이전",
            actionPendingIntent(ACTION_PREV, 1)
        ).build()

        val toggleIcon = if (playing) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        val toggleLabel = if (playing) "일시정지" else "재생"
        val toggleAction = Notification.Action.Builder(
            Icon.createWithResource(this, toggleIcon),
            toggleLabel,
            actionPendingIntent(ACTION_TOGGLE, 2)
        ).build()

        val nextAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_next),
            "다음",
            actionPendingIntent(ACTION_NEXT, 3)
        ).build()

        val restartAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_revert),
            "처음으로",
            actionPendingIntent(ACTION_RESTART, 6)
        ).build()

        val style = Notification.MediaStyle()
            .setShowActionsInCompactView(1, 2, 3)
        mediaSession?.sessionToken?.let { style.setMediaSession(it) }

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(artist)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openPi)
            .setDeleteIntent(actionPendingIntent(ACTION_DISMISS, 4))
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .addAction(rewindAction)
            .addAction(prevAction)
            .addAction(toggleAction)
            .addAction(nextAction)
            .addAction(restartAction)
            .setStyle(style)
        defaultArtwork?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (MediaBridge.serviceInstance === this) {
            MediaBridge.serviceInstance = null
        }
        isInForeground = false
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
            mediaSession = null
        } catch (_: Exception) {
        }
        defaultArtwork = null
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "음악 재생 컨트롤",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
    }
}
