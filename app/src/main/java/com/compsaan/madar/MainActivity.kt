package com.compsaan.madar

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ProgressBar
import android.widget.Toast
import android.content.res.ColorStateList
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var offlineView: LinearLayout
    private lateinit var splashView: LinearLayout
    private lateinit var updateView: LinearLayout
    private lateinit var updateVersionText: TextView
    private lateinit var updateStatusText: TextView
    private lateinit var updateProgress: ProgressBar
    private lateinit var updateButton: FrameLayout
    private lateinit var updateButtonText: TextView
    private lateinit var updateLoadingLines: LinearLayout
    private lateinit var updateDownloadingRow: LinearLayout
    private var updateDownloadId = -1L
    private var updateSourceIndex = 0
    private var installPromptShown = false
    private val updateHandler = Handler(Looper.getMainLooper())
    private val updatePoll = object : Runnable { override fun run() { pollUpdateDownload(); if (updateDownloading) updateHandler.postDelayed(this, 500) } }
    private val updateReceiver = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { if (i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) == updateDownloadId) pollUpdateDownload() } }
    private val updateLoadingAnimators = mutableListOf<ObjectAnimator>()
    private var updateChecked = false
    private var updateDownloading = false
    private var latestVersion = ""
    private var mirrorApkUrl = ""
    private var githubApkUrl = ""
    private var downloadedApk: File? = null
    private var splashHidden = false
    private var splashHideRequested = false
    private var splashShownAt = 0L
    private val splashHandler = Handler(Looper.getMainLooper())
    private var pageLoaded = false
    private var triedMirror = false
    private var lastBackPress = 0L
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var openBellOnLoad = false
    private val googleSignInInFlight = AtomicBoolean(false)
    // Keyboard/back coordination: native IME insets + visible-frame
    // heuristic + JS focused-editable report. First back with the
    // keyboard open closes ONLY the keyboard; second back navigates.
    @Volatile private var imeVisibleByInsets = false
    @Volatile private var imeVisibleByFrame = false
    @Volatile private var editableFocused = false
    @Volatile private var jsKeyboardLikely = false
    @Volatile private var suppressImeVisibleUntil = 0L

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread {
                if (updateView.visibility != View.VISIBLE) offlineView.visibility = View.GONE
                if (!pageLoaded && updateView.visibility != View.VISIBLE) loadPlatform()
                checkForUpdate()
            }
        }
        override fun onLost(network: Network) {
            runOnUiThread { if (!hasConnection()) { hideSplash(); offlineView.visibility = View.VISIBLE } }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Madar notifications: channel in Madar identity, native permission
        // dialog on first open (before login), token fetched when Firebase
        // config is present. All guarded so the app runs before setup ends.
        MadarMessagingService.ensureChannel(this)
        requestNotificationPermission()
        openBellOnLoad = intent?.getBooleanExtra(MadarMessagingService.EXTRA_OPEN_BELL, false) == true
        fetchPushToken()

        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                // Cache restored for instant open; session token lives in
                // native storage, so cached code can no longer lose the
                // account. Background check below refreshes stale platform.
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = userAgentString + " MadarApp/" + BuildConfig.VERSION_NAME
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url.toString()
                    if (url.startsWith(PRIMARY_URL) || url.startsWith(MIRROR_URL) ||
                        url.contains("script.google.com") || url.contains("googleapis.com")
                    ) return false
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, request.url)); true
                    } catch (e: Exception) { true }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    pageLoaded = true
                    offlineView.visibility = View.GONE
                    view.evaluateJavascript(BACK_BRIDGE_JS, null)
                    injectPushToken()
                    if (openBellOnLoad) { openBellOnLoad = false; openBell() }
                    waitForPlatformReady(view, 0)
                }

                override fun onReceivedError(
                    view: WebView, request: WebResourceRequest, error: WebResourceError
                ) {
                    if (!request.isForMainFrame) return
                    if (!triedMirror) {
                        triedMirror = true
                        view.loadUrl(MIRROR_URL)
                    } else if (!hasConnection()) {
                        hideSplash()
                        offlineView.visibility = View.VISIBLE
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    view: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams
                ): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    return try {
                        filePicker.launch(params.createIntent()); true
                    } catch (e: Exception) {
                        fileCallback = null; false
                    }
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                try {
                    val request = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(mimeType)
                        addRequestHeader("User-Agent", userAgent)
                        addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                        setTitle(URLUtil.guessFileName(url, contentDisposition, mimeType))
                        setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        )
                        setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            URLUtil.guessFileName(url, contentDisposition, mimeType)
                        )
                    }
                    (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                    Toast.makeText(this@MainActivity, "بدأ التحميل", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "تعذر بدء التحميل", Toast.LENGTH_SHORT).show()
                }
            }
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(SessionBridge(this), "MadarNative")

        offlineView = buildOfflineView()
        splashView = buildSplashView()
        splashShownAt = System.currentTimeMillis()
        updateView = buildUpdateView()
        try {
            val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(updateReceiver, filter, Context.RECEIVER_EXPORTED)
            else registerReceiver(updateReceiver, filter)
        } catch (e: Exception) { }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(webView)
            addView(offlineView)
            addView(splashView)
            addView(updateView)
        }
        setContentView(root)
        installKeyboardTracking(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        val cm = getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(networkCallback)

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
            pageLoaded = true
            hideSplash()
        } else if (hasConnection()) {
            loadPlatform()
        } else {
            hideSplash()
            offlineView.visibility = View.VISIBLE
        }
        if (hasConnection()) checkForUpdate()
    }


    // Approved splash model: sharp black, logo, "Madar", three yellow dots. No glow.
    private fun buildSplashView(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(132), dp(132))
        }
        val name = TextView(this).apply {
            text = "Madar"
            setTextColor(Color.WHITE)
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.015f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }
        val dots = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(8), dp(4), dp(8))
            elevation = dp(4).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        for (i in 0 until 3) {
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(255, 184, 0))
                }
                layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                    if (i > 0) marginStart = dp(9)
                }
            }
            dots.addView(dot)
            ObjectAnimator.ofPropertyValuesHolder(
                dot,
                PropertyValuesHolder.ofFloat(View.ALPHA, 0.25f, 1f, 0.25f),
                PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, 0f, -dp(5).toFloat(), 0f)
            ).apply {
                duration = 1100
                startDelay = i * 180L
                repeatCount = ObjectAnimator.INFINITE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(logo); addView(name); addView(dots)
        }
    }

    // Splash keeps its original basic duration: logo, Madar and the three
    // dots complete their cycle leisurely, the SAME minimum whether the
    // user is signed in or signed out. Faster opening must not cut it.
    private fun hideSplash() {
        if (splashHidden || splashHideRequested) return
        splashHideRequested = true
        val elapsed = System.currentTimeMillis() - splashShownAt
        val remaining = (1600L - elapsed).coerceAtLeast(0L)
        splashHandler.postDelayed({
            splashHidden = true
            splashHandler.removeCallbacksAndMessages(null)
            if (::splashView.isInitialized) {
                splashView.animate().alpha(0f).setDuration(300).withEndAction {
                    splashView.visibility = View.GONE
                }.start()
            }
        }, remaining)
    }

    // Keep the one native splash until the platform itself is ready
    // (session restored), so a signed-in user never sees a welcome flash.
    private fun waitForPlatformReady(view: WebView, attempt: Int) {
        if (splashHidden) return
        if (attempt > 40) { hideSplash(); return }
        view.evaluateJavascript("window.__madarReady ? 'yes' : 'no'") { result ->
            if (result != null && result.contains("yes")) {
                hideSplash()
            } else {
                splashHandler.postDelayed({ waitForPlatformReady(view, attempt + 1) }, 100)
            }
        }
    }

    private fun buildOfflineView(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val title = TextView(this).apply {
            text = "لا يوجد اتصال بالإنترنت"
            setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
        }
        val body = TextView(this).apply {
            text = "تحقق من اتصالك ثم حاول مرة أخرى."
            setTextColor(Color.rgb(163, 163, 163)); textSize = 15f; gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(24))
        }
        val retry = Button(this).apply {
            text = "إعادة المحاولة"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.rgb(255, 184, 0))
            setPadding(dp(36), dp(12), dp(36), dp(12))
            setOnClickListener {
                if (hasConnection()) {
                    offlineView.visibility = View.GONE
                    triedMirror = false
                    loadPlatform()
                } else {
                    Toast.makeText(this@MainActivity, "لا يوجد اتصال بعد", Toast.LENGTH_SHORT).show()
                }
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(title); addView(body); addView(retry)
        }
    }


    // Forced update screen: Madar identity, compact, only "update now".
    // No close, no remind-later, back does not bypass.
    private fun buildUpdateView(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val yellow = Color.rgb(255, 184, 0)
        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(104), dp(104))
        }
        val name = TextView(this).apply {
            text = "Madar"
            setTextColor(Color.WHITE); textSize = 28f
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val title = TextView(this).apply {
            text = "يتوفر تحديث جديد"
            setTextColor(Color.WHITE); textSize = 22f
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(30) }
        }
        updateVersionText = TextView(this).apply {
            setTextColor(yellow); textSize = 15f; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val body = TextView(this).apply {
            text = "حدّث التطبيق للمتابعة"
            setTextColor(Color.rgb(163, 163, 163)); textSize = 15f; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        updateProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0
            progressTintList = ColorStateList.valueOf(yellow)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(240), ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(26) }
        }
        updateStatusText = TextView(this).apply {
            setTextColor(Color.rgb(163, 163, 163)); textSize = 14f; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        updateButtonText = TextView(this).apply {
            text = "تحديث الآن"
            setTextColor(Color.BLACK); textSize = 17f
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        }
        // Approved Madar loading indicator: three close thin vertical
        // lines (2dp wide, 4dp gap, 18dp tall) lengthening/shortening
        // in alternation — same style as the web .madar-loading-lines.
        updateLoadingLines = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(20)
            ).apply { marginStart = dp(10) }
            repeat(3) { index ->
                val line = View(this@MainActivity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(2).toFloat()
                        setColor(yellow)
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(2), dp(18)).apply {
                        if (index > 0) marginStart = dp(4)
                    }
                }
                addView(line)
                updateLoadingAnimators.add(
                    ObjectAnimator.ofFloat(line, View.SCALE_Y, 0.35f, 1f).apply {
                        duration = 360
                        startDelay = index * 120L
                        repeatCount = ObjectAnimator.INFINITE
                        repeatMode = ObjectAnimator.REVERSE
                        interpolator = AccelerateDecelerateInterpolator()
                    }
                )
            }
        }
        updateDownloadingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(22) }
            addView(TextView(this@MainActivity).apply {
                text = "جارٍ التنزيل…"
                setTextColor(Color.WHITE); textSize = 17f
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            })
            addView(updateLoadingLines)
        }
        updateButtonText.text = "تثبيت الآن"
        updateButton = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(yellow)
            }
            isClickable = true; isFocusable = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(240), dp(54))
                .apply { topMargin = dp(26) }
            addView(updateButtonText.apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            })
            setOnClickListener { downloadedApk?.let { installApk(it) } }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(logo); addView(name); addView(title); addView(updateVersionText)
            addView(body); addView(updateProgress); addView(updateStatusText); addView(updateDownloadingRow); addView(updateButton)
        }
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split("."); val pb = b.split(".")
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrNull(i)?.toIntOrNull() ?: 0
            val vb = pb.getOrNull(i)?.toIntOrNull() ?: 0
            if (va != vb) return va - vb
        }
        return 0
    }

    // If the check fails or the device is offline, the app opens normally.
    private fun checkForUpdate() {
        if (updateChecked || !::updateView.isInitialized) return
        updateChecked = true
        Thread {
            var info: JSONObject? = null
            for (url in VERSION_URLS) {
                try {
                    val conn = URL(url + "?t=" + System.currentTimeMillis())
                        .openConnection() as HttpURLConnection
                    conn.connectTimeout = 4000; conn.readTimeout = 4000
                    conn.setRequestProperty("Cache-Control", "no-cache")
                    if (conn.responseCode == 200) {
                        info = JSONObject(conn.inputStream.bufferedReader().readText())
                        break
                    }
                } catch (e: Exception) { /* try next source */ }
            }
            val json = info ?: return@Thread
            val latest = json.optString("version")
            if (latest.isEmpty()) return@Thread
            if (compareVersions(latest, BuildConfig.VERSION_NAME) > 0) {
                latestVersion = latest
                mirrorApkUrl = json.optString("mirrorUrl")
                githubApkUrl = json.optString("githubUrl")
                runOnUiThread {
                    hideSplash()
                    offlineView.visibility = View.GONE
                    updateVersionText.text = "الإصدار " + latest
                    updateView.visibility = View.VISIBLE
                    updateView.bringToFront()
                    startOrReattachUpdateDownload()
                }
            }
        }.start()
    }

    private fun setUpdateLoading(loading: Boolean) {
        updateDownloadingRow.visibility = if (loading) View.VISIBLE else View.GONE
        updateLoadingLines.visibility = if (loading) View.VISIBLE else View.GONE
        updateLoadingAnimators.forEach { animator ->
            if (loading) { if (!animator.isStarted) animator.start() }
            else animator.cancel()
        }
    }

    private fun updatePrefs() = getSharedPreferences("madar_update", Context.MODE_PRIVATE)
    private fun updateApkFile(): File =
        File(File(getExternalFilesDir(null), "updates"), "Madar-v" + latestVersion + ".apk")

    // Forced update downloads automatically via DownloadManager: no
    // download button, continues in background if the user leaves the
    // page/app, and progress reattaches on return from the persisted id.
    private fun startOrReattachUpdateDownload() {
        if (latestVersion.isEmpty()) return
        val prefs = updatePrefs()
        if (prefs.getString("version", "") == latestVersion) {
            updateDownloadId = prefs.getLong("downloadId", -1L)
            updateSourceIndex = prefs.getInt("sourceIndex", 0)
            if (updateDownloadId > 0 && pollUpdateDownload()) return
            val existing = updateApkFile()
            if (existing.exists() && existing.length() > 0 && prefs.getBoolean("complete", false)) {
                onUpdateDownloadComplete(existing); return
            }
        }
        enqueueUpdateDownload(0)
    }

    private fun enqueueUpdateDownload(sourceIndex: Int) {
        val urls = listOf(mirrorApkUrl, githubApkUrl).filter { it.isNotEmpty() }
        if (urls.isEmpty()) return
        updateSourceIndex = ((sourceIndex % urls.size) + urls.size) % urls.size
        try {
            val dir = File(getExternalFilesDir(null), "updates").apply { mkdirs() }
            File(dir, "Madar-v" + latestVersion + ".apk").delete()
            val request = DownloadManager.Request(Uri.parse(urls[updateSourceIndex])).apply {
                setTitle("Madar " + latestVersion)
                setDescription("جارٍ تنزيل التحديث")
                setMimeType("application/vnd.android.package-archive")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                setAllowedOverMetered(true); setAllowedOverRoaming(true)
                setDestinationInExternalFilesDir(
                    this@MainActivity, null, "updates/Madar-v" + latestVersion + ".apk"
                )
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            updateDownloadId = dm.enqueue(request)
            updatePrefs().edit().putString("version", latestVersion)
                .putLong("downloadId", updateDownloadId)
                .putInt("sourceIndex", updateSourceIndex)
                .putBoolean("complete", false).apply()
            installPromptShown = false
            showUpdateDownloading(0)
        } catch (e: Exception) {
            scheduleUpdateRetry()
        }
    }

    private fun showUpdateDownloading(pct: Int) {
        updateDownloading = true
        updateButton.visibility = View.GONE
        updateProgress.visibility = View.VISIBLE
        updateProgress.progress = pct
        updateStatusText.text = "جارٍ التنزيل " + pct + "%"
        setUpdateLoading(true)
        updateHandler.removeCallbacks(updatePoll)
        updateHandler.postDelayed(updatePoll, 500)
    }

    private fun scheduleUpdateRetry() {
        // Automatic retry/fallback: mirror -> GitHub -> mirror..., no button.
        updateDownloading = true
        setUpdateLoading(true)
        updateProgress.visibility = View.VISIBLE
        updateStatusText.text = "تعذر التنزيل، إعادة المحاولة تلقائيًا…"
        updateHandler.postDelayed({ enqueueUpdateDownload(updateSourceIndex + 1) }, 5000)
    }

    // Returns true if a persisted download was found and handled.
    private fun pollUpdateDownload(): Boolean {
        if (updateDownloadId <= 0) return false
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = try {
            dm.query(DownloadManager.Query().setFilterById(updateDownloadId))
        } catch (e: Exception) { null } ?: return false
        cursor.use {
            if (!it.moveToFirst()) return false
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val downloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val file = updateApkFile()
                    if (file.exists() && file.length() > 0) onUpdateDownloadComplete(file)
                    else scheduleUpdateRetry()
                }
                DownloadManager.STATUS_FAILED -> {
                    val urls = listOf(mirrorApkUrl, githubApkUrl).filter { u -> u.isNotEmpty() }
                    if (updateSourceIndex < urls.lastIndex) enqueueUpdateDownload(updateSourceIndex + 1)
                    else scheduleUpdateRetry()
                }
                else -> {
                    val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0
                    if (!updateDownloading || updateDownloadingRow.visibility != View.VISIBLE) showUpdateDownloading(pct)
                    else {
                        updateProgress.progress = pct
                        updateStatusText.text = "جارٍ التنزيل " + pct + "%"
                    }
                }
            }
            return true
        }
    }

    private fun onUpdateDownloadComplete(file: File) {
        updateDownloading = false
        downloadedApk = file
        updatePrefs().edit().putBoolean("complete", true).apply()
        updateHandler.removeCallbacks(updatePoll)
        setUpdateLoading(false)
        updateProgress.visibility = View.VISIBLE
        updateProgress.progress = 100
        updateStatusText.text = "اكتمل التنزيل 100%"
        updateButtonText.text = "تثبيت الآن"
        updateButton.visibility = View.VISIBLE
        if (!installPromptShown) { installPromptShown = true; installApk(file) }
    }

    private fun installApk(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            updateStatusText.text = "تعذر فتح التثبيت، حاول مرة أخرى"
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED) return
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
    }

    private fun fetchPushToken() {
        try {
            if (FirebaseApp.getApps(this).isEmpty()) return // config not added yet
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (task.isSuccessful && !task.result.isNullOrEmpty()) {
                    pendingPushToken = task.result
                    injectPushToken()
                }
            }
        } catch (e: Exception) { /* push not configured yet */ }
    }

    private fun injectPushToken() {
        val token = pendingPushToken ?: MadarMessagingService.savedToken(this) ?: return
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            "window.__madarPushToken && window.__madarPushToken(" +
                org.json.JSONObject.quote(token) + ")", null
        )
    }

    private fun openBell() {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            "window.__madarOpenBell && window.__madarOpenBell()", null
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(MadarMessagingService.EXTRA_OPEN_BELL, false)) openBell()
    }

    private fun loadPlatform() {
        triedMirror = false
        webView.loadUrl(PRIMARY_URL)
        checkPlatformUpdateInBackground()
    }

    private var platformUpdateChecked = false

    // Non-blocking: if the published platform changed since last launch,
    // clear the WebView cache and reload once so fixes arrive promptly
    // without slowing the normal cached open.
    private fun checkPlatformUpdateInBackground() {
        if (platformUpdateChecked) return
        platformUpdateChecked = true
        Thread {
            try {
                val conn = URL(PRIMARY_URL).openConnection() as HttpURLConnection
                conn.requestMethod = "HEAD"
                conn.connectTimeout = 4000; conn.readTimeout = 4000
                conn.setRequestProperty("Cache-Control", "no-cache")
                if (conn.responseCode != 200) return@Thread
                val stamp = conn.getHeaderField("ETag")
                    ?: conn.getHeaderField("Last-Modified") ?: return@Thread
                val prefs = getSharedPreferences("madar_platform_store", Context.MODE_PRIVATE)
                val known = prefs.getString("platform_stamp", null)
                if (known == stamp) return@Thread
                prefs.edit().putString("platform_stamp", stamp).apply()
                if (known != null) {
                    runOnUiThread {
                        if (updateView.visibility != View.VISIBLE) {
                            webView.clearCache(true)
                            webView.reload()
                        }
                    }
                }
            } catch (e: Exception) { /* offline/slow: keep cached platform */ }
        }.start()
    }

    private fun hasConnection(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // Track real IME visibility two native ways (WindowInsets IME type,
    // and the visible-display-frame shrink that works with adjustResize
    // on OEMs that report insets late), coordinated with the page's
    // focused-editable report through the JS bridge.
    private fun installKeyboardTracking(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            imeVisibleByInsets =
                insets.isVisible(WindowInsetsCompat.Type.ime()) && ime.bottom > 0
            insets
        }
        try {
            ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                imeVisibleByInsets =
                    insets.isVisible(WindowInsetsCompat.Type.ime()) && ime.bottom > 0
                insets
            }
            ViewCompat.requestApplyInsets(root)
        } catch (e: Exception) { /* page-side decision still governs */ }
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val rect = Rect()
            root.getWindowVisibleDisplayFrame(rect)
            val screenHeight = root.rootView.height
            if (screenHeight > 0) {
                val hidden = screenHeight - rect.bottom
                imeVisibleByFrame = hidden > screenHeight * 0.15
            }
        }
    }

    private fun keyboardOpen(): Boolean {
        if (System.currentTimeMillis() < suppressImeVisibleUntil) return false
        if (imeVisibleByInsets || imeVisibleByFrame) return true
        // Fallback for OEMs where neither native signal fires: the page
        // reports an editable focused AND the visual viewport shrunk
        // like a keyboard opened. Focus alone is NOT enough (user may
        // have swiped the keyboard away; then back must navigate).
        return editableFocused && jsKeyboardLikely
    }

    private fun dismissKeyboardOnly() {
        // Optimistically clear every signal so a quick second back
        // navigates instead of re-dismissing a closing keyboard.
        suppressImeVisibleUntil = System.currentTimeMillis() + 450L
        imeVisibleByInsets = false
        imeVisibleByFrame = false
        jsKeyboardLikely = false
        editableFocused = false
        try {
            WindowInsetsControllerCompat(window, webView)
                .hide(WindowInsetsCompat.Type.ime())
        } catch (e: Exception) { /* fall through to IMM */ }
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(webView.windowToken, 0)
            currentFocus?.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
        } catch (e: Exception) { /* already hidden */ }
        // Blur the page input too, so the keyboard does not reopen and
        // the next back is a plain navigation back. Screen unchanged.
        webView.evaluateJavascript(
            "window.__madarBlurEditable && window.__madarBlurEditable()", null
        )
    }

    private fun handleBack() {
        // Forced update: back never bypasses the update screen.
        if (::updateView.isInitialized && updateView.visibility == View.VISIBLE) return
        if (offlineView.visibility == View.VISIBLE) { confirmExit(); return }
        // Deterministic: the PAGE decides. An editable focused means
        // this back closes ONLY the keyboard (page blurs it, native
        // hides the IME) and stays on the same screen — regardless of
        // OEM IME-inset/viewport signals, which intermittently never
        // fired on the user's phone (adjustResize + gesture nav), so
        // back navigated with the keyboard still open. The next back,
        // with nothing focused, navigates. Native signals remain only
        // as a fallback if the page script is not ready yet.
        webView.evaluateJavascript("window.__madarBack ? window.__madarBack() : 'nojs'") { result ->
            when {
                result != null && result.contains("keyboard") -> dismissKeyboardOnly()
                result != null && result.contains("handled") -> { /* navigated in page */ }
                result != null && result.contains("root") -> confirmExit()
                keyboardOpen() -> dismissKeyboardOnly()
                else -> confirmExit()
            }
        }
    }

    private fun confirmExit() {
        val now = System.currentTimeMillis()
        if (now - lastBackPress < 2000) {
            finish()
        } else {
            lastBackPress = now
            Toast.makeText(this, "اضغط مرة أخرى للخروج", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (::updateView.isInitialized && updateView.visibility == View.VISIBLE && latestVersion.isNotEmpty()) {
            if (!pollUpdateDownload()) startOrReattachUpdateDownload()
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(updateReceiver) } catch (e: Exception) { }
        updateHandler.removeCallbacks(updatePoll)
        try {
            getSystemService(ConnectivityManager::class.java)
                .unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) { /* already unregistered */ }
        webView.destroy()
        super.onDestroy()
    }

    // Native session storage: token in app SharedPreferences, independent
    // of WebView origin (Pages vs mirror) and cache. Cleared only by the
    // platform on explicit logout / server-confirmed expiry.
    inner class SessionBridge(private val ctx: Context) {
        private fun prefs() = ctx.getSharedPreferences("madar_session_store", Context.MODE_PRIVATE)
        @JavascriptInterface fun startGoogleSignIn(nonce: String) {
            // Explicit button flow only: GetSignInWithGoogleOption opens the
            // account chooser immediately on tap. The GetGoogleIdOption
            // bottom-sheet flow is intentionally NOT tried first: on this
            // device/Play-services combination it never presented UI and
            // never returned, so the fallback was unreachable and the web
            // button stayed on its loading indicator.
            if (!googleSignInInFlight.compareAndSet(false, true)) return
            runOnUiThread {
                lifecycleScope.launch {
                    fun reportError(code: String, detail: String) {
                        val safeDetail = detail.replace(Regex("[\\r\\n]"), " ").take(240)
                        android.util.Log.w("MadarGoogle", "$code: $safeDetail")
                        if (!isFinishing && !isDestroyed) {
                            webView.evaluateJavascript(
                                "window.__madarGoogleError && window.__madarGoogleError(" +
                                    JSONObject.quote(code) + "," + JSONObject.quote(safeDetail) + ")", null
                            )
                        }
                    }
                    try {
                        if (nonce.isBlank()) {
                            reportError("missing_nonce", "empty nonce from platform")
                            return@launch
                        }
                        if (isFinishing || isDestroyed) {
                            reportError("activity_not_ready", "activity finishing or destroyed")
                            return@launch
                        }
                        val playServicesOk = try {
                            val info = packageManager.getPackageInfo("com.google.android.gms", 0)
                            info.applicationInfo?.enabled == true
                        } catch (e: Exception) { false }
                        if (!playServicesOk) {
                            reportError(
                                "play_services_unavailable",
                                "Google Play services missing or disabled"
                            )
                            return@launch
                        }
                        val option = GetSignInWithGoogleOption.Builder(GOOGLE_WEB_CLIENT_ID)
                            .setNonce(nonce)
                            .build()
                        val request = GetCredentialRequest.Builder()
                            .addCredentialOption(option)
                            .build()
                        // Hard native ceiling: even if Play services never
                        // presents UI and never calls back, control returns
                        // to the page and the button is restored.
                        val result = withTimeoutOrNull(60_000L) {
                            CredentialManager.create(this@MainActivity)
                                .getCredential(this@MainActivity, request)
                        }
                        if (result == null) {
                            reportError(
                                "timeout",
                                "no account selection within 60s (chooser did not open or was left open)"
                            )
                            return@launch
                        }
                        val credential = result.credential
                        if (credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                            reportError("unexpected_credential", credential.type)
                            return@launch
                        }
                        val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
                        if (!isFinishing && !isDestroyed) {
                            webView.evaluateJavascript(
                                "window.__madarGoogleCredential && window.__madarGoogleCredential(" +
                                    JSONObject.quote(token) + ")", null
                            )
                        }
                    } catch (e: GetCredentialCancellationException) {
                        reportError("cancelled", e.javaClass.simpleName + ": " + e.message)
                    } catch (e: GetCredentialException) {
                        // e.type is the stable diagnostic (e.g.
                        // android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL);
                        // surface it to the page instead of a bare "failed".
                        reportError(e.type ?: "get_credential_failed", e.message ?: "")
                    } catch (e: Exception) {
                        reportError("failed", e.javaClass.simpleName + ": " + e.message)
                    } finally {
                        googleSignInInFlight.set(false)
                    }
                }
            }
        }
        // Page reports focused editable + visual-viewport shrink so back
        // can tell "keyboard open" from "input focused, keyboard swiped
        // away" even when OEM IME insets are unreliable.
        @JavascriptInterface fun setKeyboardState(focused: Boolean, likely: Boolean) {
            editableFocused = focused
            jsKeyboardLikely = likely
            if (focused && likely) suppressImeVisibleUntil = 0L
        }
        @JavascriptInterface fun getDeviceId(): String { val p=ctx.getSharedPreferences("madar_device_store", Context.MODE_PRIVATE); var id=p.getString("device_id","") ?: ""; if(id.isEmpty()){ id=java.util.UUID.randomUUID().toString(); p.edit().putString("device_id",id).apply() }; return id }
        @JavascriptInterface fun getSessionToken(): String = prefs().getString("token", "") ?: ""
        @JavascriptInterface fun setSessionToken(token: String) {
            prefs().edit().putString("token", token).apply()
        }
        @JavascriptInterface fun clearSessionToken() {
            prefs().edit().remove("token").apply()
        }
    }

    companion object {
        @Volatile var pendingPushToken: String? = null
        private const val GOOGLE_WEB_CLIENT_ID =
            "895591761026-1f85iv8m66vf4g11ph4rld3rtvegr4ci.apps.googleusercontent.com"
        private const val PRIMARY_URL = "https://compsaan.github.io/MadarInvest/"
        private const val MIRROR_URL =
            "https://cdn.jsdelivr.net/gh/compsaan/MadarInvest@main/index.html"
        private val VERSION_URLS = listOf(
            "https://compsaan.github.io/MadarInvest/app-version.json",
            "https://cdn.jsdelivr.net/gh/compsaan/MadarInvest@main/app-version.json",
            "https://raw.githubusercontent.com/compsaan/MadarInvest/main/app-version.json"
        )

        // Delegates phone back to the platform's own navigation (one back system):
        // open sheet first, then platform history, root only at welcome/home.
        private const val BACK_BRIDGE_JS = """
            (function() {
              if (window.__madarKeyboardBridgeInstalled) return;
              window.__madarKeyboardBridgeInstalled = true;
              var baseline = 0;
              function viewH() {
                return (window.visualViewport && window.visualViewport.height) ||
                  window.innerHeight || 0;
              }
              function editable(el) {
                if (!el) return false;
                if (el.isContentEditable) return true;
                var tag = (el.tagName || '').toUpperCase();
                if (tag === 'TEXTAREA' || tag === 'SELECT') return true;
                if (tag !== 'INPUT') return false;
                var t = (el.type || 'text').toLowerCase();
                return ['checkbox','radio','button','submit','reset','file','hidden','image'].indexOf(t) < 0;
              }
              function report() {
                var focused = editable(document.activeElement);
                var h = viewH();
                if (!focused && h > baseline) baseline = h;
                var likely = focused && baseline > 0 && h > 0 && h < baseline * 0.82;
                try {
                  if (window.MadarNative && MadarNative.setKeyboardState)
                    MadarNative.setKeyboardState(focused, likely);
                } catch (e) {}
              }
              window.__madarBlurEditable = function() {
                try {
                  if (editable(document.activeElement)) document.activeElement.blur();
                } catch (e) {}
                report();
              };
              document.addEventListener('focusin', function() {
                report(); setTimeout(report, 350);
              }, true);
              document.addEventListener('focusout', function() {
                setTimeout(report, 60);
              }, true);
              window.addEventListener('resize', report);
              if (window.visualViewport)
                window.visualViewport.addEventListener('resize', report);
              window.addEventListener('orientationchange', function() {
                baseline = 0; setTimeout(report, 350);
              });
              report();
            })();
            window.__madarBack = function() {
              try {
                if (editable(document.activeElement)) {
                  document.activeElement.blur(); report(); return 'keyboard';
                }
                var sheet = document.getElementById('actionSheet');
                if (sheet && sheet.classList.contains('show')) { closeSheet(); return 'handled'; }
                if (typeof state !== 'undefined' && state.history && state.history.length > 0) {
                  goBack(); return 'handled';
                }
                var screen = (typeof state !== 'undefined' && state.screen) || 'welcome';
                if (screen !== 'welcome' && screen !== 'home') { goBack(); return 'handled'; }
              } catch (e) {}
              return 'root';
            };
        """
    }
}
