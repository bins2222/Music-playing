package com.mymusichub.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader

class MainActivity : AppCompatActivity() {

    private var bgPlayEnabled = false
    private var pausedByTransientFocus = false
    private var pausedByOtherMedia = false
    private var splashDismissed = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var webView: WebView
    private lateinit var audioManager: AudioManager
    private lateinit var bgBtn: TextView
    private lateinit var outerContainer: FrameLayout

    private var splashOverlay: ImageView? = null
    private var splashBitmap: Bitmap? = null
    private var focusRequest: AudioFocusRequest? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null

    private val dismissSplashRunnable = Runnable {
        dismissSplash()
    }

    private inner class BackgroundWebView(context: Context) : WebView(context) {
        override fun onWindowVisibilityChanged(visibility: Int) {
            if (bgPlayEnabled && (visibility == View.GONE || visibility == View.INVISIBLE)) {
                return
            }
            super.onWindowVisibilityChanged(visibility)
        }
    }

    private inner class NativeMediaBridge {
        @JavascriptInterface
        fun updateState(title: String, artist: String, playing: Boolean) {
            runOnUiThread {
                val startedPlaying = !MediaBridge.lastPlaying && playing
                MediaBridge.lastTitle = title
                MediaBridge.lastArtist = artist
                MediaBridge.lastPlaying = playing
                if (startedPlaying) {
                    pausedByTransientFocus = false
                    pausedByOtherMedia = false
                    mainHandler.removeCallbacks(autoResumeRunnable)
                    requestAudioFocus()
                }
                MediaBridge.serviceInstance?.refreshMedia()
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startKeepAliveService()
            MediaBridge.serviceInstance?.refreshMedia()
        } else {
            Toast.makeText(
                this,
                "알림을 허용해야 상단바·잠금화면 재생 컨트롤러가 표시됩니다.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        fileUploadCallback?.onReceiveValue(uris)
        fileUploadCallback = null
    }

    private val autoResumeRunnable = Runnable {
        if (pausedByOtherMedia) {
            pausedByOtherMedia = false
            requestAudioFocus()
            resumePlaybackInWebView()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            if (!pausedByOtherMedia) return
            val otherMediaPlaying = configs.any { cfg ->
                val usage = cfg.audioAttributes?.usage ?: return@any false
                usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
            }
            mainHandler.removeCallbacks(autoResumeRunnable)
            if (!otherMediaPlaying) {
                mainHandler.postDelayed(autoResumeRunnable, 1800L)
            }
        }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        runOnUiThread {
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    pauseAndTrack { wasPlaying ->
                        if (wasPlaying || pausedByTransientFocus) {
                            pausedByTransientFocus = true
                        }
                    }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (pausedByTransientFocus) {
                        pausedByTransientFocus = false
                        resumePlaybackInWebView()
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    val wasInterruptedTransiently = pausedByTransientFocus
                    pausedByTransientFocus = false
                    pauseAndTrack { wasPlaying ->
                        if (wasPlaying || wasInterruptedTransiently) {
                            pausedByOtherMedia = true
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bgPlayEnabled = false

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        MediaBridge.onCommand = { cmd ->
            runOnUiThread { handleMediaCommand(cmd) }
        }
        startKeepAliveService()
        requestNotificationPermissionIfNeeded()
        try {
            audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
        } catch (_: Exception) {
        }

        outerContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0f0f12"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val
