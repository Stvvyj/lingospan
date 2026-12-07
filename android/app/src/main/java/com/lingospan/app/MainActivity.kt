package com.lingospan.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var rootContainer: FrameLayout
    private lateinit var otaManager: OtaUpdateManager
    private var lastOtaCheckAt = System.currentTimeMillis()
    private var stoppedAt = 0L
    @Volatile
    private var isRecordingActive: Boolean = false
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingFileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var batteryPromptShownThisSession: Boolean = false
    private var webViewDestroyed: Boolean = false

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (grants.containsKey(Manifest.permission.RECORD_AUDIO)) {
            getSharedPreferences("lingospan_app_prefs", Context.MODE_PRIVATE).edit().putBoolean("mic_asked", true).apply()
        }

        val req = pendingWebPermissionRequest
        pendingWebPermissionRequest = null
        if (req != null) {
            if (micGranted) {
                req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else {
                req.deny()
                Toast.makeText(this, "需要麥克風權限才能進行錄音與即時口譯", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFileChooserCallback
        pendingFileChooserCallback = null
        if (callback == null) return@registerForActivityResult

        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        otaManager = OtaUpdateManager(
            activity = this,
            isRecordingProvider = { isRecordingActive },
            onReloadWebRequested = { webView.loadUrl(BuildConfig.BASE_WEB_ORIGIN) }
        )

        webView = WebView(this)
        // No overscroll stretch/glow: the pinned top bar must never be dragged with the page
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        // Android 15 (targetSdk 35) forces edge-to-edge: keep the page clear of the
        // status bar, navigation bar, display cutout and on-screen keyboard.
        rootContainer = FrameLayout(this).apply {
            addView(
                webView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
        setContentView(rootContainer)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        applySystemBarTheme(light = false)

        configureWebView()
        requestStartupPermissions()
        setupBackNavigation()

        webView.loadUrl(BuildConfig.BASE_WEB_ORIGIN)

        // Automatic background dual-layer OTA check shortly after launch
        webView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                otaManager.checkForUpdates(userInitiated = false)
            }
        }, 2200L)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false

        webView.addJavascriptInterface(BridgeJsInterface(this, otaManager), "AndroidBridge")

        // Keep the page's renderer process at "important" priority even while another app (IG, FB…)
        // is in front, so Android does not reclaim it first under memory pressure mid-meeting.
        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                if (isAppMainDocument(uri)) {
                    return try {
                        val stream = otaManager.openActiveWebHtmlStream()
                        WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf("Cache-Control" to "no-store"),
                            stream
                        )
                    } catch (_: Throwable) {
                        null
                    }
                }
                return null
            }

            // If Android still kills the renderer, do not let the whole app crash: rebuild the page.
            // The transcript checkpoint and the IndexedDB audio backup are restored on reload.
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (isRecordingActive) onRecordingStateChanged(false, "")
                try {
                    rootContainer.removeView(webView)
                    webView.destroy()
                } catch (_: Throwable) {
                }
                webViewDestroyed = true
                Toast.makeText(this@MainActivity, "系統回收了頁面記憶體，正在重新載入並還原會議…", Toast.LENGTH_LONG).show()
                recreate()
                return true
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                if (isAppMainDocument(uri)) return false
                // Open external links (Google AI Studio, docs, etc.) in external browser.
                // Only plain web/mail links: never hand intent:, file:, content: or other schemes to the system.
                val scheme = uri.scheme?.lowercase().orEmpty()
                if (scheme != "https" && scheme != "http" && scheme != "mailto") return true
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
                    true
                } catch (_: Throwable) {
                    false
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    val fromApp = request.origin?.let {
                        it.scheme.equals("https", ignoreCase = true) && it.host.equals("stvvyj.github.io", ignoreCase = true)
                    } == true
                    if (!wantsAudio || !fromApp) {
                        request.deny()
                        return@runOnUiThread
                    }
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED
                    ) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    } else {
                        pendingWebPermissionRequest = request
                        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            perms.add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        audioPermissionLauncher.launch(perms.toTypedArray())
                    }
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                pendingFileChooserCallback?.onReceiveValue(null)
                pendingFileChooserCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Throwable) {
                    pendingFileChooserCallback = null
                    false
                }
            }
        }
    }

    /** Colour the area behind the status / navigation bars to match the page theme. */
    fun applySystemBarTheme(light: Boolean) {
        val bg = if (light) Color.parseColor("#F3F6FA") else Color.parseColor("#101318")
        rootContainer.setBackgroundColor(bg)
        @Suppress("DEPRECATION")
        window.statusBarColor = bg
        @Suppress("DEPRECATION")
        window.navigationBarColor = bg
        val controller = WindowCompat.getInsetsController(window, rootContainer)
        controller.isAppearanceLightStatusBars = light
        controller.isAppearanceLightNavigationBars = light
    }

    private fun isAppMainDocument(uri: Uri): Boolean {
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.host.equals("stvvyj.github.io", ignoreCase = true)) return false
        val path = uri.path.orEmpty()
        return path == "/lingospan" || path == "/lingospan/" || path == "/lingospan/index.html"
    }

    private fun requestStartupPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            audioPermissionLauncher.launch(needed.toTypedArray())
        }
    }

    fun isBatteryOptimizationIgnored(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    /** "granted"、"prompt"（還能跳出系統詢問）或 "blocked"（使用者選了不再詢問，只能到設定開啟） */
    fun micPermissionState(): String {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return "granted"
        val asked = getSharedPreferences("lingospan_app_prefs", Context.MODE_PRIVATE).getBoolean("mic_asked", false)
        return if (asked && !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.RECORD_AUDIO)) "blocked" else "prompt"
    }

    fun requestMicPermission() {
        if (micPermissionState() == "blocked") { openAppPermissionSettings(); return }
        audioPermissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
    }

    fun openAppPermissionSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            Toast.makeText(this, "請到「設定 → 應用程式 → LingoSpan → 權限」開啟麥克風", Toast.LENGTH_LONG).show()
        }
    }

    fun requestBatteryOptimizationExemption() {
        if (isBatteryOptimizationIgnored()) return
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
            }
        }
    }

    fun onRecordingStateChanged(active: Boolean, title: String) {
        isRecordingActive = active
        if (active) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val svcIntent = Intent(this, RecordingKeepAliveService::class.java).apply {
                action = RecordingKeepAliveService.ACTION_START
                putExtra(RecordingKeepAliveService.EXTRA_TITLE, title)
            }
            try {
                ContextCompat.startForegroundService(this, svcIntent)
            } catch (_: Throwable) {
            }
            maybePromptBatteryWhitelistOnce()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val stopIntent = Intent(this, RecordingKeepAliveService::class.java).apply {
                action = RecordingKeepAliveService.ACTION_STOP
            }
            try {
                startService(stopIntent)
            } catch (_: Throwable) {
            }
        }
    }

    private fun maybePromptBatteryWhitelistOnce() {
        if (batteryPromptShownThisSession || isBatteryOptimizationIgnored()) return
        val prefs = getSharedPreferences("lingospan_app_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("battery_prompt_shown", false)) return
        batteryPromptShownThisSession = true
        prefs.edit().putBoolean("battery_prompt_shown", true).apply()

        // 優先用 App 內的漂亮對話框；舊版網頁沒有時才用系統對話框
        showWebDialogOr("lingoSpanAskBattery") { showNativeBatteryDialog() }
    }

    private fun showNativeBatteryDialog() {
        AlertDialog.Builder(this, R.style.Theme_LingoSpan_Dialog)
            .setTitle("🔋 開啟背景錄音防斷線保護")
            .setMessage("為了避免手機關閉螢幕或切換 App 時，Android 省電機制中斷錄音與 AI 轉錄，建議允許 LingoSpan「不受電池最佳化限制」。")
            .setPositiveButton("立即開啟（推薦）") { _, _ -> requestBatteryOptimizationExemption() }
            .setNegativeButton("稍後再說", null)
            .show()
    }

    /** 呼叫網頁端的對話框函式（window.<fn>），網頁沒有這個函式時改用 [fallback]。 */
    private fun showWebDialogOr(fn: String, fallback: () -> Unit) {
        if (webViewDestroyed) { fallback(); return }
        webView.evaluateJavascript(
            "(function(){try{return typeof window.$fn==='function'&&!!window.$fn();}catch(e){return false;}})()"
        ) { result -> if (result != "true") fallback() }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // First let the page close its top-most layer (dialog, menu, sub-page).
                if (webViewDestroyed) {
                    moveTaskToBack(true)
                    return
                }
                webView.evaluateJavascript(
                    "(function(){try{return !!(window.lingoSpanBack&&window.lingoSpanBack());}catch(e){return false;}})()"
                ) { result ->
                    if (result != "true") leaveApp()
                }
            }

            private fun leaveApp() {
                if (isRecordingActive) {
                    showWebDialogOr("lingoSpanConfirmBackground") {
                        AlertDialog.Builder(this@MainActivity, R.style.Theme_LingoSpan_Dialog)
                            .setTitle("正在錄音中")
                            .setMessage("要縮到背景繼續錄音嗎？逐字稿會持續轉錄，不會中斷。")
                            .setPositiveButton("縮到背景繼續錄") { _, _ -> moveTaskToBack(true) }
                            .setNegativeButton("留在畫面", null)
                            .show()
                    }
                } else {
                    moveTaskToBack(true)
                }
            }
        })
    }

    override fun onPause() {
        super.onPause()
        // CRITICAL: Never pause WebView timers or audio pipelines while recording so screen-off recording never drops!
        if (isRecordingActive && !webViewDestroyed) {
            webView.onResume()
            webView.resumeTimers()
        }
    }

    override fun onStart() {
        super.onStart()
        if (stoppedAt > 0L && !webViewDestroyed) {
            val away = System.currentTimeMillis() - stoppedAt
            stoppedAt = 0L
            queryPageBusy { busy -> otaManager.onAppForegrounded(away, busy) }
        }
    }

    override fun onStop() {
        super.onStop()
        if (webViewDestroyed) return
        if (isRecordingActive) {
            webView.resumeTimers()
        }
        stoppedAt = System.currentTimeMillis()
        queryPageBusy { busy -> otaManager.onAppBackgrounded(busy) }
    }

    /** Asks the page whether it is recording or processing, so an update never cuts a job short. */
    private fun queryPageBusy(callback: (Boolean) -> Unit) {
        if (isRecordingActive) {
            callback(true)
            return
        }
        try {
            webView.evaluateJavascript(
                "(function(){try{return !!(window.lingoSpanIsBusy&&window.lingoSpanIsBusy());}catch(e){return false;}})()"
            ) { result -> callback(result == "true") }
        } catch (_: Throwable) {
            callback(true)
        }
    }

    override fun onResume() {
        super.onResume()
        if (webViewDestroyed) return
        webView.onResume()
        webView.resumeTimers()
        // Back in the foreground and not recording: look for updates (at most every 10 minutes)
        val now = System.currentTimeMillis()
        if (!isRecordingActive && now - lastOtaCheckAt > 10 * 60 * 1000L) {
            lastOtaCheckAt = now
            otaManager.checkForUpdates(userInitiated = false)
        }
    }

    override fun onDestroy() {
        if (isRecordingActive) {
            val stopIntent = Intent(this, RecordingKeepAliveService::class.java).apply {
                action = RecordingKeepAliveService.ACTION_STOP
            }
            try {
                startService(stopIntent)
            } catch (_: Throwable) {
            }
        }
        if (!webViewDestroyed) webView.destroy()
        super.onDestroy()
    }
}
