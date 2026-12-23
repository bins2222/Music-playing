package com.mymusichub.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader

class MainActivity : AppCompatActivity() {

    private var pausedByExternalAudio = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var webView: WebView
    private lateinit var audioManager: AudioManager
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null

    private inner class BackgroundWebView(context: Context) : WebView(context) {
        override fun onWindowVisibilityChanged(visibility: Int) {
            if (visibility == View.GONE || visibility == View.INVISIBLE) {
                return
            }
            super.onWindowVisibilityChanged(visibility)
        }
    }

    private inner class NativeMediaBridge {
        @JavascriptInterface
        fun updateState(title: String, artist: String, playing: Boolean, desired: Boolean) {
            runOnUiThread {
                val wasPlaying = MediaBridge.lastPlaying
                MediaBridge.lastTitle = title
                MediaBridge.lastArtist = artist
                MediaBridge.lastPlaying = playing

                if (playing) {
                    pausedByExternalAudio = false
                    mainHandler.removeCallbacks(autoResumeRunnable)
                    if (MediaBridge.serviceInstance == null) {
                        startKeepAliveService()
                    }
                } else if (!desired) {
                    pausedByExternalAudio = false
                    mainHandler.removeCallbacks(autoResumeRunnable)
                } else if (wasPlaying && desired) {
                    pausedByExternalAudio = true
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
        if (pausedByExternalAudio) {
            pausedByExternalAudio = false
            resumePlaybackInWebView()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            if (!pausedByExternalAudio) return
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

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        pausedByExternalAudio = false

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

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0f0f12"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = BackgroundWebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        container.addView(webView)
        setContentView(container)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = true
            allowContentAccess = true
        }

        webView.addJavascriptInterface(NativeMediaBridge(), "NativeMedia")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectMediaObserver()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: return false
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }
        }

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun injectMediaObserver() {
        val js = """
            (function(){
              if (window.__nativeMediaBound) return;
              window.__nativeMediaBound = true;
              var lastSig = '';
              setInterval(function(){
                try {
                  var playing = (typeof isPlaying !== 'undefined') ? !!isPlaying : false;
                  var desired = (typeof desiredPlaying !== 'undefined') ? !!desiredPlaying : playing;
                  var title = 'MyMusic Hub';
                  var artist = '';
                  if (typeof currentTrackId !== 'undefined' && currentTrackId && typeof getTrackById === 'function') {
                    var t = getTrackById(currentTrackId);
                    if (t) {
                      title = t.memo ? ((t.title || 'MyMusic Hub') + ' (' + t.memo + ')') : (t.title || 'MyMusic Hub');
                      artist = (typeof formatTrackArtists === 'function') ? (formatTrackArtists(t) || '') : (t.artist || '');
                    }
                  }
                  var sig = title + '|||' + artist + '|||' + (playing ? '1' : '0') + '|||' + (desired ? '1' : '0');
                  if (sig !== lastSig) {
                    lastSig = sig;
                    if (window.NativeMedia && typeof window.NativeMedia.updateState === 'function') {
                      window.NativeMedia.updateState(title, artist, playing, desired);
                    }
                  }
                } catch (e) {}
              }, 300);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun handleMediaCommand(cmd: String) {
        if (!::webView.isInitialized) return
        pausedByExternalAudio = false
        mainHandler.removeCallbacks(autoResumeRunnable)

        when (cmd) {
            "play" -> {
                resumePlaybackInWebView()
            }
            "pause", "stop" -> {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof desiredPlaying!=='undefined'){desiredPlaying=false;}if(typeof isPlaying!=='undefined'&&isPlaying&&typeof togglePlayPause==='function'){togglePlayPause();}else{if(typeof ytPlayer!=='undefined'&&ytPlayer&&typeof ytPlayer.pauseVideo==='function'){ytPlayer.pauseVideo();}document.querySelectorAll('audio,video').forEach(function(m){try{m.pause();}catch(e){}});}}catch(e){}})()",
                    null
                )
            }
            "toggle" -> {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof togglePlayPause==='function'){togglePlayPause();}}catch(e){}})()",
                    null
                )
            }
            "next" -> {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof playNext==='function'){playNext(false);}}catch(e){}})()",
                    null
                )
            }
            "prev" -> {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof playPrev==='function'){playPrev();}}catch(e){}})()",
                    null
                )
            }
        }
    }

    private fun resumePlaybackInWebView() {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            "(function(){try{if(typeof isPlaying!=='undefined'&&!isPlaying&&typeof togglePlayPause==='function'){togglePlayPause();}}catch(e){}})()",
            null
        )
    }

    private fun startKeepAliveService() {
        try {
            val svc = Intent(this, MusicForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "백그라운드 서비스 시작 생략: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoResumeRunnable)
        MediaBridge.onCommand = null
        try {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        } catch (_: Exception) {
        }
        try {
            stopService(Intent(this, MusicForegroundService::class.java))
            if (::webView.isInitialized) {
                webView.destroy()
            }
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
