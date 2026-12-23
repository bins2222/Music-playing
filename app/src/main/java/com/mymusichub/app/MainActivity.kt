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

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0f0f12"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0f0f12"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        bgBtn = createPillButton("백그라운드 OFF") {
            bgPlayEnabled = !bgPlayEnabled
            updateToggleButtons()
            Toast.makeText(
                this,
                if (bgPlayEnabled) "백그라운드 재생 켜짐" else "백그라운드 재생 꺼짐",
                Toast.LENGTH_SHORT
            ).show()
        }

        topBar.addView(bgBtn)
        updateToggleButtons()

        webView = BackgroundWebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        root.addView(topBar)
        root.addView(webView)
        outerContainer.addView(root)
        showOriginalSplashIfPresent()
        setContentView(outerContainer)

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

    private fun findSplashAssetName(): String? {
        return try {
            val files = assets.list("") ?: return null
            val targets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                setOf(
                    "splash.png", "splash.jpg", "splash.jpeg",
                    "splash.webp", "splash.heic", "splash.heif"
                )
            } else {
                setOf("splash.png", "splash.jpg", "splash.jpeg", "splash.webp")
            }
            files.firstOrNull { targets.contains(it.lowercase()) }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeOriginalSplashBitmap(assetName: String): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            assets.open(assetName).use { BitmapFactory.decodeStream(it, null, bounds) }

            val dm = resources.displayMetrics
            val targetMaxDim = maxOf(dm.widthPixels, dm.heightPixels, 3840)
            val safeDecodeLimit = 4096

            var sample = 1
            while ((bounds.outWidth / sample) > safeDecodeLimit ||
                (bounds.outHeight / sample) > safeDecodeLimit
            ) {
                sample *= 2
            }

            val rotationDegrees = try {
                assets.open(assetName).use { stream ->
                    val exif = ExifInterface(stream)
                    when (exif.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                }
            } catch (_: Exception) {
                0f
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            var bmp = assets.open(assetName).use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null

            if (rotationDegrees != 0f) {
                val matrix = Matrix().apply { postRotate(rotationDegrees) }
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                if (rotated !== bmp) bmp.recycle()
                bmp = rotated
            }

            if (bmp.width > targetMaxDim || bmp.height > targetMaxDim) {
                val ratio = minOf(
                    targetMaxDim.toFloat() / bmp.width.toFloat(),
                    targetMaxDim.toFloat() / bmp.height.toFloat()
                )
                val outW = (bmp.width * ratio).toInt().coerceAtLeast(1)
                val outH = (bmp.height * ratio).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(bmp, outW, outH, true)
                if (scaled !== bmp) bmp.recycle()
                bmp = scaled
            }

            bmp
        } catch (_: Exception) {
            null
        }
    }

    private fun showOriginalSplashIfPresent() {
        val assetName = findSplashAssetName() ?: return
        val bmp = decodeOriginalSplashBitmap(assetName) ?: return
        splashBitmap = bmp
        splashDismissed = false

        val imgView = ImageView(this).apply {
            setBackgroundColor(Color.parseColor("#0f0f12"))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bmp)
            isClickable = true
            isFocusable = true
            setOnClickListener { dismissSplash() }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        splashOverlay = imgView
        outerContainer.addView(imgView)
        mainHandler.postDelayed(dismissSplashRunnable, 1100L)
    }

    private fun dismissSplash() {
        if (splashDismissed) return
        splashDismissed = true
        mainHandler.removeCallbacks(dismissSplashRunnable)
        val view = splashOverlay ?: return
        view.animate()
            .alpha(0f)
            .setDuration(280L)
            .withEndAction {
                outerContainer.removeView(view)
                view.setImageDrawable(null)
                splashOverlay = null
                splashBitmap?.recycle()
                splashBitmap = null
            }
            .start()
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

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun createPillButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener { onClick() }
        }
    }

    private fun stylePill(btn: TextView, enabled: Boolean, activeColor: String) {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat()
            setColor(Color.parseColor(if (enabled) activeColor else "#23232c"))
        }
        btn.background = bg
        btn.setTextColor(Color.parseColor(if (enabled) "#ffffff" else "#b8b8c8"))
    }

    private fun updateToggleButtons() {
        bgBtn.text = if (bgPlayEnabled) "백그라운드 ON" else "백그라운드 OFF"
        stylePill(bgBtn, bgPlayEnabled, "#6d28d9")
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
                  var title = 'MyMusic Hub';
                  var artist = '';
                  if (typeof currentTrackId !== 'undefined' && currentTrackId && typeof getTrackById === 'function') {
                    var t = getTrackById(currentTrackId);
                    if (t) {
                      title = t.memo ? ((t.title || 'MyMusic Hub') + ' (' + t.memo + ')') : (t.title || 'MyMusic Hub');
                      artist = (typeof formatTrackArtists === 'function') ? (formatTrackArtists(t) || '') : (t.artist || '');
                    }
                  }
                  var sig = title + '|||' + artist + '|||' + (playing ? '1' : '0');
                  if (sig !== lastSig) {
                    lastSig = sig;
                    if (window.NativeMedia && typeof window.NativeMedia.updateState === 'function') {
                      window.NativeMedia.updateState(title, artist, playing);
                    }
                  }
                } catch (e) {}
              }, 500);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun handleMediaCommand(cmd: String) {
        if (!::webView.isInitialized) return
        pausedByTransientFocus = false
        pausedByOtherMedia = false
        mainHandler.removeCallbacks(autoResumeRunnable)

        when (cmd) {
            "play" -> {
                requestAudioFocus()
                resumePlaybackInWebView()
            }
            "pause" -> {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof isPlaying!=='undefined'&&isPlaying&&typeof togglePlayPause==='function'){togglePlayPause();}}catch(e){}})()",
                    null
                )
            }
            "toggle" -> {
                if (!MediaBridge.lastPlaying) requestAudioFocus()
                webView.evaluateJavascript(
                    "(function(){try{if(typeof togglePlayPause==='function'){togglePlayPause();}}catch(e){}})()",
                    null
                )
            }
            "next" -> {
                requestAudioFocus()
                webView.evaluateJavascript(
                    "(function(){try{if(typeof playNext==='function'){playNext(false);}}catch(e){}})()",
                    null
                )
            }
            "prev" -> {
                requestAudioFocus()
                webView.evaluateJavascript(
                    "(function(){try{if(typeof playPrev==='function'){playPrev();}}catch(e){}})()",
                    null
                )
            }
        }
    }

    private fun pauseAndTrack(callback: (Boolean) -> Unit) {
        val wasNativePlaying = MediaBridge.lastPlaying
        if (!::webView.isInitialized) {
            callback(false)
            return
        }
        webView.evaluateJavascript(
            "(function(){try{var p=(typeof isPlaying!=='undefined'&&isPlaying)||(typeof desiredPlaying!=='undefined'&&desiredPlaying);if(p&&typeof togglePlayPause==='function'){if(typeof isPlaying!=='undefined'&&isPlaying){togglePlayPause();}else{desiredPlaying=false;}return '1';}}catch(e){}return '0';})()"
        ) { res ->
            callback(res == "\"1\"" || wasNativePlaying)
        }
    }

    private fun resumePlaybackInWebView() {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            "(function(){try{if(typeof isPlaying!=='undefined'&&!isPlaying&&typeof togglePlayPause==='function'){togglePlayPause();}}catch(e){}})()",
            null
        )
    }

    private fun requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(audioFocusChangeListener)
                    .setAcceptsDelayedFocusGain(true)
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
        } catch (_: Exception) {
        }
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

    override fun onStart() {
        super.onStart()
        if (MediaBridge.serviceInstance == null) {
            startKeepAliveService()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!bgPlayEnabled) {
            pausedByTransientFocus = false
            pausedByOtherMedia = false
            mainHandler.removeCallbacks(autoResumeRunnable)
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof isPlaying!=='undefined'&&isPlaying&&typeof togglePlayPause==='function'){togglePlayPause();}else if(typeof desiredPlaying!=='undefined'){desiredPlaying=false;}}catch(e){}})()",
                    null
                )
            }
            MediaBridge.lastPlaying = false
            try {
                stopService(Intent(this, MusicForegroundService::class.java))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoResumeRunnable)
        mainHandler.removeCallbacks(dismissSplashRunnable)
        splashOverlay?.animate()?.cancel()
        splashOverlay?.setImageDrawable(null)
        splashOverlay = null
        splashBitmap?.recycle()
        splashBitmap = null
        MediaBridge.onCommand = null
        try {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        } catch (_: Exception) {
        }
        try {
            stopService(Intent(this, MusicForegroundService::class.java))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            }
            if (::webView.isInitialized) {
                webView.destroy()
            }
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
