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
import android.os.IBinder

object MediaBridge {
    var onCommand: ((String) -> Unit)? = null
    var serviceInstance: MusicForegroundService? = null
    var lastTitle: String = "MyMusic Hub"
    var lastArtist: String = "음악 재생 대기 중"
    var lastPlaying: Boolean = false
}

class MusicForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "mymusichub_playback"
        const val NOTIF_ID = 1001
        const val ACTION_PREV = "com.mymusichub.app.ACTION_PREV"
        const val ACTION_TOGGLE = "com.mymusichub.app.ACTION_TOGGLE"
        const val ACTION_NEXT = "com.mymusichub.app.ACTION_NEXT"
        const val ACTION_DISMISS = "com.mymusichub.app.ACTION_DISMISS"
    }

    private var mediaSession: MediaSession? = null
    private var defaultArtwork: Bitmap? = null
    private var isInForeground: Boolean = false
    private var isDismissed: Boolean = false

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
        })
        session.isActive = true
        mediaSession = session
        updateSessionMetadataAndState()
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

    fun refreshMedia() {
        if (isDismissed) return
        try {
            mediaSession?.isActive = true
            updateSessionMetadataAndState()
            val notification = buildNotification()
            if (MediaBridge.lastPlaying) {
                if (!isInForeground) {
                    enterForeground(notification)
                } else {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIF_ID, notification)
                }
            } else {
                if (isInForeground) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        stopForeground(STOP_FOREGROUND_DETACH)
                    } else {
                        @Suppress("DEPRECATION")
                        stopForeground(false)
                    }
                    isInForeground = false
                }
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
        }
    }

    private fun updateSessionMetadataAndState() {
        val session = mediaSession ?: return
        val title = MediaBridge.lastTitle.ifBlank { "MyMusic Hub" }
        val artist = MediaBridge.lastArtist.ifBlank { "MyMusic Hub" }
        val playing = MediaBridge.lastPlaying

        val stateCode = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS

        val playbackState = PlaybackState.Builder()
            .setActions(actions)
            .setState(stateCode, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (playing) 1f else 0f)
            .build()
        session.setPlaybackState(playbackState)

        val metaBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
        defaultArtwork?.let { metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ART, it) }
        session.setMetadata(metaBuilder.build())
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

        val style = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.sessionToken?.let { style.setMediaSession(it) }

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(artist)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openPi)
            .setDeleteIntent(actionPendingIntent(ACTION_DISMISS, 4))
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .addAction(prevAction)
            .addAction(toggleAction)
            .addAction(nextAction)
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
