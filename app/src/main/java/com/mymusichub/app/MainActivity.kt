package com.mymusichub.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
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
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MyMusicHub"
    }

    private var pausedByExternalAudio = false
    private var pendingBackupContent: String? = null
    private var isActivityInForeground = false
    private var lastServiceStartAttemptMs = 0L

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
            updateStateWithTime(
                title,
                artist,
                playing,
                desired,
                MediaBridge.lastPositionMs.toDouble(),
                MediaBridge.lastDurationMs.toDouble()
            )
        }

        @JavascriptInterface
        fun updateStateWithTime(
            title: String,
            artist: String,
            playing: Boolean,
            desired: Boolean,
            positionMs: Double,
            durationMs: Double
        ) {
            val safePosMs = if (positionMs.isFinite()) positionMs.toLong().coerceAtLeast(0L) else 0L
            val safeDurMs = if (durationMs.isFinite()) durationMs.toLong().coerceAtLeast(0L) else 0L

            runOnUiThread {
                val wasPlaying = MediaBridge.lastPlaying
                val metaChanged = MediaBridge.lastTitle != title ||
                    MediaBridge.lastArtist != artist ||
                    MediaBridge.lastPlaying != playing ||
                    MediaBridge.lastDurationMs != safeDurMs

                MediaBridge.lastTitle = title
                MediaBridge.lastArtist = artist
                MediaBridge.lastPlaying = playing
                MediaBridge.lastPositionMs = safePosMs
                MediaBridge.lastDurationMs = safeDurMs

                if (playing) {
                    pausedByExternalAudio = false
                    mainHandler.removeCallbacks(autoResumeRunnable)
                    if (MediaBridge.serviceInstance == null) {
                        // Only start a new foreground service when app is in foreground (Android 12+ rule)
                        startKeepAliveService(forceIfBackground = false)
                    }
                } else if (!desired) {
                    pausedByExternalAudio = false
                    mainHandler.removeCallbacks(autoResumeRunnable)
                } else if (wasPlaying && desired) {
                    pausedByExternalAudio = true
                }

                if (metaChanged) {
                    MediaBridge.serviceInstance?.refreshMedia()
                } else {
                    MediaBridge.serviceInstance?.refreshPositionOnly()
                }
            }
        }

        @JavascriptInterface
        fun saveBackupFile(filename: String, content: String) {
            runOnUiThread {
                pendingBackupContent = content
                val safeName = filename.trim().ifBlank { "mymusic-hub-backup.json" }
                try {
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, safeName)
                    }
                    backupSaveLauncher.launch(intent)
                } catch (e: Exception) {
                    pendingBackupContent = null
                    Toast.makeText(
                        this@MainActivity,
                        "백업 저장 창을 열지 못했습니다: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun checkYoutubePlayable(ytId: String, reqSeq: Int) {
            val cleanId = ytId.trim()
            if (cleanId.length != 11) {
                dispatchYtCheckResult(reqSeq, cleanId, "unknown", "")
                return
            }
            Thread {
                try {
                    // 1. Fast oEmbed check (401/403 = uploader disabled embed, 404 = deleted/private)
                    val oembedUrl = URL("https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v=$cleanId&format=json")
                    val oConn = (oembedUrl.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 3500
                        readTimeout = 3500
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
                    }
                    val oCode = try { oConn.responseCode } finally { oConn.disconnect() }
                    if (oCode == 401 || oCode == 403) {
                        dispatchYtCheckResult(reqSeq, cleanId, "blocked", "업로더가 외부 재생을 차단함")
                        return@Thread
                    }
                    if (oCode == 404) {
                        dispatchYtCheckResult(reqSeq, cleanId, "blocked", "삭제되었거나 비공개 영상")
                        return@Thread
                    }

                    // 2. Real embed page check with app's Referer (catches Content ID / copyright embed blocks)
                    val embedUrl = URL("https://www.youtube.com/embed/$cleanId?enablejsapi=1&origin=https://appassets.androidplatform.net")
                    val eConn = (embedUrl.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 4000
                        readTimeout = 4000
                        requestMethod = "GET"
                        setRequestProperty("Referer", "https://appassets.androidplatform.net/")
                        setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9,en;q=0.8")
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
                    }
                    val body = try {
                        val stream = if (eConn.responseCode in 200..299) eConn.inputStream else eConn.errorStream
                        stream?.bufferedReader()?.use { it.readText() } ?: ""
                    } finally {
                        eConn.disconnect()
                    }

                    val blockedByEmbed = body.contains("\"status\":\"UNPLAYABLE\"") ||
                        body.contains("\"status\":\"ERROR\"") ||
                        body.contains("\"status\":\"LOGIN_REQUIRED\"") ||
                        body.contains("EMBED_DISABLED") ||
                        body.contains("VIDEO_UNAVAILABLE") ||
                        body.contains("unavailable_message") ||
                        body.contains("Watch on YouTube") ||
                        body.contains("YouTube에서 보기") ||
                        body.contains("\"playableInEmbed\":false")

                    if (blockedByEmbed) {
                        dispatchYtCheckResult(reqSeq, cleanId, "blocked", "저작권·퍼가기 차단 영상")
                    } else if (oCode == 200 && (body.contains("\"status\":\"OK\"") || body.contains("\"playableInEmbed\":true") || body.contains("ytcfg.set"))) {
                        dispatchYtCheckResult(reqSeq, cleanId, "ok", "")
                    } else {
                        dispatchYtCheckResult(reqSeq, cleanId, "unknown", "")
                    }
                } catch (_: Exception) {
                    dispatchYtCheckResult(reqSeq, cleanId, "unknown", "")
                }
            }.start()
        }
    }

    private fun dispatchYtCheckResult(reqSeq: Int, ytId: String, status: String, reason: String) {
        val idJson = JSONObject.quote(ytId)
        val statusJson = JSONObject.quote(status)
        val reasonJson = JSONObject.quote(reason)
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof window.__onNativeYtCheck==='function'){window.__onNativeYtCheck($reqSeq,$idJson,$statusJson,$reasonJson);}}catch(e){}})()",
                    null
                )
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startKeepAliveService(forceIfBackground = false)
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

    private val backupSaveLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val dataToSave = pendingBackupContent
        pendingBackupContent = null
        if (result.resultCode == Activity.RESULT_OK && dataToSave != null) {
            val uri = result.data?.data
            if (uri != null) {
                try {
                    contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        out.write(dataToSave.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    Toast.makeText(this, "백업 파일이 저장되었습니다!", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "백업 저장 실패: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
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
        isActivityInForeground = true

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        MediaBridge.onCommand = { cmd ->
            runOnUiThread { handleMediaCommand(cmd) }
        }
        MediaBridge.onSeekTo = { posMs ->
            runOnUiThread { handleSeekTo(posMs) }
        }
        startKeepAliveService(forceIfBackground = true)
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

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "(function(){try{return (typeof window.__handleAndroidBack==='function')?window.__handleAndroidBack():'pass';}catch(e){return 'pass';}})()"
                    ) { result ->
                        val handled = result != null && result.contains("handled")
                        if (!handled) {
                            if (MediaBridge.lastPlaying) {
                                // Keep music playing smoothly in background instead of destroying the activity
                                moveTaskToBack(true)
                            } else {
                                isEnabled = false
                                onBackPressedDispatcher.onBackPressed()
                                isEnabled = true
                            }
                        }
                    }
                } else if (MediaBridge.lastPlaying) {
                    moveTaskToBack(true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        isActivityInForeground = true
        if (MediaBridge.lastPlaying && MediaBridge.serviceInstance == null) {
            startKeepAliveService(forceIfBackground = false)
        }
    }

    override fun onStop() {
        isActivityInForeground = false
        super.onStop()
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
              if (!window.__nativeDownloadBound) {
                window.__nativeDownloadBound = true;
                var blobMap = new Map();
                var origCreate = URL.createObjectURL.bind(URL);
                var origRevoke = URL.revokeObjectURL.bind(URL);
                URL.createObjectURL = function(obj) {
                  var u = origCreate(obj);
                  try { blobMap.set(u, obj); } catch (e) {}
                  return u;
                };
                URL.revokeObjectURL = function(u) {
                  setTimeout(function(){
                    try { blobMap.delete(u); } catch (e) {}
                    try { origRevoke(u); } catch (e) {}
                  }, 3000);
                };
                var origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                  try {
                    var href = this.getAttribute('href') || this.href || '';
                    var dl = this.getAttribute('download') || this.download || '';
                    if (window.NativeMedia && typeof window.NativeMedia.saveBackupFile === 'function' && (dl || href.indexOf('blob:') === 0)) {
                      var fname = dl || ('mymusic-hub-backup-' + new Date().toISOString().slice(0, 10) + '.json');
                      if (href.indexOf('blob:') === 0) {
                        var blob = blobMap.get(href);
                        if (blob && typeof FileReader !== 'undefined') {
                          var reader = new FileReader();
                          reader.onload = function() {
                            window.NativeMedia.saveBackupFile(fname, String(reader.result || ''));
                          };
                          reader.readAsText(blob);
                          return;
                        }
                        fetch(href).then(function(r){ return r.text(); }).then(function(txt){
                          window.NativeMedia.saveBackupFile(fname, txt);
                        }).catch(function(){});
                        return;
                      } else if (href.indexOf('data:') === 0) {
                        fetch(href).then(function(r){ return r.text(); }).then(function(txt){
                          window.NativeMedia.saveBackupFile(fname, txt);
                        }).catch(function(){});
                        return;
                      }
                    }
                  } catch (e) {}
                  return origAnchorClick.apply(this, arguments);
                };
              }

              if (window.__nativeMediaBound) return;
              window.__nativeMediaBound = true;
              var lastSig = '';
              var lastPosSec = -1;
              var lastDurSec = -1;
              setInterval(function(){
                try {
                  var playing = (typeof isPlaying !== 'undefined') ? !!isPlaying : false;
                  var desired = (typeof desiredPlaying !== 'undefined') ? !!desiredPlaying : playing;
                  var title = 'MyMusic Hub';
                  var artist = '';
                  var cur = 0;
                  var dur = 0;
                  if (typeof currentTrackId !== 'undefined' && currentTrackId && typeof getTrackById === 'function') {
                    var t = getTrackById(currentTrackId);
                    if (t) {
                      title = t.memo ? ((t.title || 'MyMusic Hub') + ' (' + t.memo + ')') : (t.title || 'MyMusic Hub');
                      artist = (typeof formatTrackArtists === 'function') ? (formatTrackArtists(t) || '') : (t.artist || '');
                      if (typeof getCurrentPlaybackTimes === 'function') {
                        var tm = getCurrentPlaybackTimes();
                        cur = tm.cur || 0;
                        dur = tm.dur || 0;
                      } else if (t.sourceType === 'youtube' && typeof ytPlayer !== 'undefined' && ytPlayer && typeof ytPlayer.getCurrentTime === 'function') {
                        cur = ytPlayer.getCurrentTime() || 0;
                        dur = ytPlayer.getDuration() || 0;
                      } else if (typeof audioEl !== 'undefined' && audioEl) {
                        cur = audioEl.currentTime || 0;
                        dur = audioEl.duration || 0;
                      }
                    }
                  }
                  if (!isFinite(cur) || cur < 0) cur = 0;
                  if (!isFinite(dur) || dur < 0) dur = 0;
                  var posSec = Math.floor(cur);
                  var durSec = Math.floor(dur);
                  var sig = title + '|||' + artist + '|||' + (playing ? '1' : '0') + '|||' + (desired ? '1' : '0');
                  var timeChanged = (posSec !== lastPosSec) || (durSec !== lastDurSec);
                  if (sig !== lastSig || timeChanged) {
                    lastSig = sig;
                    lastPosSec = posSec;
                    lastDurSec = durSec;
                    var posMs = Math.round(cur * 1000);
                    var durMs = Math.round(dur * 1000);
                    if (window.NativeMedia && typeof window.NativeMedia.updateStateWithTime === 'function') {
                      window.NativeMedia.updateStateWithTime(title, artist, playing, desired, posMs, durMs);
                    } else if (window.NativeMedia && typeof window.NativeMedia.updateState === 'function') {
                      window.NativeMedia.updateState(title, artist, playing, desired);
                    }
                  }
                } catch (e) {}
              }, 500);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun handleSeekTo(posMs: Long) {
        if (!::webView.isInitialized) return
        val safePos = posMs.coerceAtLeast(0L)
        val sec = safePos / 1000.0
        MediaBridge.lastPositionMs = safePos
        MediaBridge.serviceInstance?.refreshPositionOnly()
        webView.evaluateJavascript(
            "(function(){try{if(typeof seekToSeconds==='function'){seekToSeconds($sec);}else if(typeof ytPlayer!=='undefined'&&ytPlayer&&typeof ytPlayer.seekTo==='function'){ytPlayer.seekTo($sec,true);}else if(typeof audioEl!=='undefined'&&audioEl){audioEl.currentTime=$sec;}}catch(e){}})()",
            null
        )
    }

    private fun handleMediaCommand(cmd: String) {
        if (!::webView.isInitialized) return
        pausedByExternalAudio = false
        mainHandler.removeCallbacks(autoResumeRunnable)

        when (cmd) {
            "play" -> {
                resumePlaybackInWebView()
            }
            "pause" -> {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof desiredPlaying!=='undefined'){desiredPlaying=false;}if(typeof isPlaying!=='undefined'&&isPlaying&&typeof togglePlayPause==='function'){togglePlayPause();}else{if(typeof ytPlayer!=='undefined'&&ytPlayer&&typeof ytPlayer.pauseVideo==='function'){ytPlayer.pauseVideo();}document.querySelectorAll('audio,video').forEach(function(m){try{m.pause();}catch(e){}});}}catch(e){}})()",
                    null
                )
            }
            "stop" -> {
                MediaBridge.lastPlaying = false
                MediaBridge.lastPositionMs = 0L
                webView.evaluateJavascript(
                    "(function(){try{if(typeof stopPlaybackCompletely==='function'){stopPlaybackCompletely('');}else{if(typeof desiredPlaying!=='undefined'){desiredPlaying=false;}if(typeof isPlaying!=='undefined'){isPlaying=false;}if(typeof ytPlayer!=='undefined'&&ytPlayer&&typeof ytPlayer.stopVideo==='function'){ytPlayer.stopVideo();}document.querySelectorAll('audio,video').forEach(function(m){try{m.pause();}catch(e){}});}}catch(e){}})()",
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
            "rewind10" -> {
                val nextMs = (MediaBridge.lastPositionMs - 10_000L).coerceAtLeast(0L)
                MediaBridge.lastPositionMs = nextMs
                MediaBridge.serviceInstance?.refreshPositionOnly()
                webView.evaluateJavascript(
                    "(function(){try{if(typeof seekBy==='function'){seekBy(-10);}else if(typeof ytPlayer!=='undefined'&&ytPlayer&&typeof ytPlayer.getCurrentTime==='function'){ytPlayer.seekTo(Math.max(0,(ytPlayer.getCurrentTime()||0)-10),true);}else if(typeof audioEl!=='undefined'&&audioEl){audioEl.currentTime=Math.max(0,(audioEl.currentTime||0)-10);}}catch(e){}})()",
                    null
                )
            }
            "forward10" -> {
                webView.evaluateJavascript(
                    "(function(){try{if(typeof seekBy==='function'){seekBy(10);}else if(typeof ytPlayer!=='undefined'&&ytPlayer&&typeof ytPlayer.getCurrentTime==='function'){ytPlayer.seekTo((ytPlayer.getCurrentTime()||0)+10,true);}else if(typeof audioEl!=='undefined'&&audioEl){audioEl.currentTime=(audioEl.currentTime||0)+10;}}catch(e){}})()",
                    null
                )
            }
            "restart" -> {
                MediaBridge.lastPositionMs = 0L
                MediaBridge.serviceInstance?.refreshPositionOnly()
                webView.evaluateJavascript(
                    "(function(){try{if(typeof seekToSeconds==='function'){seekToSeconds(0);}else if(typeof ytPlayer!=='undefined'&&ytPlayer&&typeof ytPlayer.seekTo==='function'){ytPlayer.seekTo(0,true);}else if(typeof audioEl!=='undefined'&&audioEl){audioEl.currentTime=0;}}catch(e){}})()",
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

    private fun startKeepAliveService(forceIfBackground: Boolean = false) {
        if (!forceIfBackground && !isActivityInForeground) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastServiceStartAttemptMs < 1500L) {
            return
        }
        lastServiceStartAttemptMs = now
        try {
            val svc = Intent(this, MusicForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        } catch (e: Exception) {
            // Silent log only — never spam Toasts when Android restricts background starts
            Log.w(TAG, "Skipped foreground service start: ${e.message}")
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoResumeRunnable)
        MediaBridge.onCommand = null
        MediaBridge.onSeekTo = null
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
