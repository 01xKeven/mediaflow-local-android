package com.mediaflow.proxy

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.atomic.AtomicBoolean

object MonetagAds {
    private const val BASE_URL = "https://01xkeven.github.io/"
    private const val MONETAG_META = """<meta name="monetag" content="60e2544511ef998616ed86f41e4c5197">"""
    private const val ZONE_IN_PAGE_PUSH = "12557531"
    private const val SRC_IN_PAGE_PUSH = "https://nap5k.com/tag.min.js"
    private const val ZONE_VIGNETTE = "12557532"
    private const val SRC_VIGNETTE = "https://n6wxm.com/vignette.min.js"
    private const val DIRECT_LINK_URL = "https://uplcm.com/4/12601001"
    private const val ONCLICK_PAGE_URL = "https://01xkeven.github.io/onclick.html"

    /** Minimum visible wait (seconds) after the ad finishes loading so Monetag counts it cleanly. */
    private const val REQUIRED_WAIT_SECONDS = 30

    /** Max time to wait for the ad script / page to load before showing the retry / AdBlock error. */
    private const val LOAD_TIMEOUT_MS = 12_000L

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Opens the verified Onclick (Popunder) page (zone 12557562) in the external browser (Chrome).
     */
    fun openOnclickInBrowser(activity: Activity): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(ONCLICK_PAGE_URL)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildAdHtml(zone: String, src: String, title: String, reportToBridge: Boolean): String {
        val bridgeHooks = if (reportToBridge) {
            """
            s.onload = function() {
              try { if (window.AdBridge) window.AdBridge.onScriptLoaded(); } catch (e) {}
            };
            s.onerror = function() {
              try { if (window.AdBridge) window.AdBridge.onScriptError(); } catch (e) {}
            };
            """.trimIndent()
        } else {
            ""
        }
        return """
        <!DOCTYPE html>
        <html lang="es">
        <head>
          <meta charset="UTF-8">
          <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
          $MONETAG_META
          <title>$title</title>
          <style>
            * { box-sizing: border-box; }
            html, body {
              margin: 0;
              padding: 0;
              width: 100%;
              min-height: 100%;
              background: #f9fafb;
              overflow-x: hidden;
              font-family: system-ui, -apple-system, sans-serif;
            }
            .placeholder {
              display: flex;
              align-items: center;
              justify-content: center;
              min-height: 120px;
              color: #6b7280;
              font-size: 13px;
              text-align: center;
              padding: 16px;
            }
          </style>
        </head>
        <body>
          <div class="placeholder">Cargando espacio patrocinado…</div>
          <script>
            (function(s){
              s.dataset.zone='$zone';
              s.src='$src';
              $bridgeHooks
            })([document.documentElement, document.body].filter(Boolean).pop().appendChild(document.createElement('script')));
          </script>
        </body>
        </html>
        """.trimIndent()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(
        webView: WebView,
        onNavigateHttp: (String) -> Unit,
        onPageFinished: (() -> Unit)? = null,
        onMainFrameError: (() -> Unit)? = null,
    ) {
        try {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webView, true)
            }
        } catch (_: Throwable) {}

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = MOBILE_UA
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.setBackgroundColor(Color.TRANSPARENT)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    onNavigateHttp(url)
                } else if (request.hasGesture() && (url.startsWith("market://") || url.startsWith("intent://"))) {
                    try {
                        val intent = if (url.startsWith("intent://")) {
                            Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                        } else {
                            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        }
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        view.context.startActivity(intent)
                    } catch (_: Throwable) {}
                }
                // Keep HTTP/HTTPS navigation inside the in-app WebView.
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                onPageFinished?.invoke()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    onMainFrameError?.invoke()
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                val temp = WebView(view.context)
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url.toString()
                        if (url.startsWith("http://") || url.startsWith("https://")) {
                            onNavigateHttp(url)
                        }
                        return true
                    }
                }
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = temp
                resultMsg.sendToTarget()
                return true
            }
        }
    }

    /**
     * Loads the Monetag In-Page Push banner (zone 12557531) strictly inside the given WebView.
     */
    fun loadBanner(activity: Activity, webView: WebView) {
        configureWebView(
            webView = webView,
            onNavigateHttp = { url ->
                if (!activity.isFinishing && !activity.isDestroyed) {
                    showInAppPageDialog(activity, url, activity.getString(R.string.ad_banner_title))
                }
            },
        )
        webView.loadDataWithBaseURL(
            BASE_URL,
            buildAdHtml(ZONE_IN_PAGE_PUSH, SRC_IN_PAGE_PUSH, "MediaFlow Local", reportToBridge = false),
            "text/html",
            "UTF-8",
            null,
        )
    }

    /**
     * Shows a required fullscreen Monetag ad gate:
     * - Vignette (zone 12557532) inside an in-app WebView when [useDirectLink] is false
     * - DirectLink / SmartLink (zone 12601001) in the external browser when [useDirectLink] is true
     * Enforces a 30-second wait so Monetag counts real impressions cleanly.
     */
    @SuppressLint("JavascriptInterface")
    fun showRequiredAdThenRun(
        activity: Activity,
        title: String = activity.getString(R.string.ad_title_6h),
        useDirectLink: Boolean = false,
        continueLabel: String = activity.getString(R.string.ad_btn_continue),
        onSuccess: () -> Unit,
        onFailed: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            onFailed()
            return
        }

        if (useDirectLink) {
            showDirectLinkInBrowser(
                activity = activity,
                title = title,
                onSuccess = onSuccess,
                onFailed = onFailed,
            )
            return
        }

        val completed = AtomicBoolean(false)
        val adLoaded = AtomicBoolean(false)
        val failed = AtomicBoolean(false)
        val countdownStarted = AtomicBoolean(false)
        val canContinue = AtomicBoolean(false)
        var secondsLeft = REQUIRED_WAIT_SECONDS
        var countdownRunnable: Runnable? = null
        var timeoutRunnable: Runnable? = null

        val dialog = Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.WHITE))
        dialog.setCancelable(false)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.WHITE)
        }

        // Top bar with title + countdown / continue button
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(32, 24, 20, 24)
            setBackgroundColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val tvTitle = TextView(activity).apply {
            text = title
            textSize = 15f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnAction = MaterialButton(activity).apply {
            text = activity.getString(R.string.ad_loading)
            textSize = 13f
            isEnabled = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#374151"))
        }

        topBar.addView(tvTitle)
        topBar.addView(btnAction)

        val container = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            setBackgroundColor(Color.parseColor("#F9FAFB"))
        }

        val webView = WebView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Error / AdBlock panel (hidden until load error or timeout)
        val errorPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val tvErrorTitle = TextView(activity).apply {
            text = activity.getString(R.string.ad_error_title)
            textSize = 19f
            setTextColor(Color.parseColor("#111827"))
            gravity = Gravity.CENTER
        }

        val tvErrorBody = TextView(activity).apply {
            text = activity.getString(R.string.ad_error_body)
            textSize = 14f
            setTextColor(Color.parseColor("#4B5563"))
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 36)
        }

        val btnRetry = MaterialButton(activity).apply {
            text = activity.getString(R.string.ad_btn_retry)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2563EB"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val btnCancel = MaterialButton(activity).apply {
            text = activity.getString(R.string.btn_cancel)
            setTextColor(Color.parseColor("#374151"))
            setBackgroundColor(Color.parseColor("#E5E7EB"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 20
            }
        }

        errorPanel.addView(tvErrorTitle)
        errorPanel.addView(tvErrorBody)
        errorPanel.addView(btnRetry)
        errorPanel.addView(btnCancel)

        container.addView(webView)
        container.addView(errorPanel)

        root.addView(topBar)
        root.addView(container)
        dialog.setContentView(root)

        val cleanup = {
            countdownRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            countdownRunnable = null
            timeoutRunnable = null
            try {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            } catch (_: Throwable) {}
        }

        val finishSuccess = {
            if (completed.compareAndSet(false, true)) {
                try { dialog.dismiss() } catch (_: Throwable) {}
                cleanup()
                onSuccess()
            }
        }

        val finishFailed = {
            if (completed.compareAndSet(false, true)) {
                try { dialog.dismiss() } catch (_: Throwable) {}
                cleanup()
                onFailed()
            }
        }

        val showErrorState = {
            if (!completed.get() && failed.compareAndSet(false, true)) {
                mainHandler.post {
                    timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    countdownRunnable?.let { mainHandler.removeCallbacks(it) }
                    webView.visibility = View.GONE
                    errorPanel.visibility = View.VISIBLE
                    btnAction.isEnabled = true
                    btnAction.text = activity.getString(R.string.btn_cancel)
                    btnAction.setBackgroundColor(Color.parseColor("#374151"))
                }
            }
        }

        val startCountdown = {
            if (!completed.get() && !failed.get() && countdownStarted.compareAndSet(false, true)) {
                mainHandler.post {
                    timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    secondsLeft = REQUIRED_WAIT_SECONDS
                    btnAction.isEnabled = false
                    btnAction.setBackgroundColor(Color.parseColor("#374151"))
                    val tick = object : Runnable {
                        override fun run() {
                            if (completed.get() || failed.get()) return
                            if (secondsLeft > 0) {
                                btnAction.text = activity.getString(R.string.ad_wait_seconds, secondsLeft)
                                secondsLeft--
                                mainHandler.postDelayed(this, 1000L)
                            } else {
                                canContinue.set(true)
                                btnAction.isEnabled = true
                                btnAction.text = continueLabel
                                btnAction.setBackgroundColor(Color.parseColor("#16A34A"))
                            }
                        }
                    }
                    countdownRunnable = tick
                    tick.run()
                }
            }
        }

        val startLoad = {
            failed.set(false)
            adLoaded.set(false)
            countdownStarted.set(false)
            canContinue.set(false)
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            countdownRunnable?.let { mainHandler.removeCallbacks(it) }

            errorPanel.visibility = View.GONE
            webView.visibility = View.VISIBLE
            btnAction.isEnabled = false
            btnAction.text = activity.getString(R.string.ad_loading)
            btnAction.setBackgroundColor(Color.parseColor("#374151"))

            val timeout = Runnable {
                if (!adLoaded.get()) {
                    showErrorState()
                }
            }
            timeoutRunnable = timeout
            mainHandler.postDelayed(timeout, LOAD_TIMEOUT_MS)

            if (useDirectLink) {
                webView.loadUrl(DIRECT_LINK_URL)
            } else {
                webView.loadDataWithBaseURL(
                    BASE_URL,
                    buildAdHtml(ZONE_VIGNETTE, SRC_VIGNETTE, "MediaFlow Local", reportToBridge = true),
                    "text/html",
                    "UTF-8",
                    null,
                )
            }
        }

        if (!useDirectLink) {
            webView.addJavascriptInterface(object {
                @JavascriptInterface
                fun onScriptLoaded() {
                    adLoaded.set(true)
                    startCountdown()
                }

                @JavascriptInterface
                fun onScriptError() {
                    showErrorState()
                }
            }, "AdBridge")
        }

        configureWebView(
            webView = webView,
            onNavigateHttp = { url -> webView.loadUrl(url) },
            onPageFinished = if (useDirectLink) {
                {
                    val cur = webView.url ?: ""
                    if (cur.startsWith("http://") || cur.startsWith("https://")) {
                        adLoaded.set(true)
                        startCountdown()
                    }
                }
            } else {
                null
            },
            onMainFrameError = { showErrorState() },
        )

        btnAction.setOnClickListener {
            when {
                canContinue.get() -> finishSuccess()
                failed.get() -> finishFailed()
            }
        }
        btnRetry.setOnClickListener { startLoad() }
        btnCancel.setOnClickListener { finishFailed() }

        dialog.setOnDismissListener {
            if (!completed.get()) {
                finishFailed()
            }
        }

        try {
            dialog.show()
            startLoad()
        } catch (_: Throwable) {
            finishFailed()
        }
    }

    /**
     * Opens the Monetag DirectLink (zone 12601001) in the user's real browser so JS anti-fraud
     * checks and hidden POST redirect forms complete properly instead of rendering blank in WebView.
     * Tracks actual time spent outside the app via [LifecycleEventObserver] and requires 30 s.
     */
    fun showDirectLinkInBrowser(
        activity: Activity,
        title: String,
        onSuccess: () -> Unit,
        onFailed: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            onFailed()
            return
        }

        val requiredMs = REQUIRED_WAIT_SECONDS * 1000L
        val completed = AtomicBoolean(false)
        val waitingForBrowser = AtomicBoolean(false)
        var pauseStartedAt = 0L
        var accumulatedAwayMs = 0L
        val lifecycleOwner = activity as? LifecycleOwner
        var dialogRef: AlertDialog? = null
        var observerRef: LifecycleEventObserver? = null

        val cleanup = {
            observerRef?.let { obs ->
                lifecycleOwner?.lifecycle?.removeObserver(obs)
            }
            observerRef = null
            try {
                dialogRef?.dismiss()
            } catch (_: Throwable) {}
            dialogRef = null
        }

        val finishSuccess = {
            if (completed.compareAndSet(false, true)) {
                cleanup()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    onSuccess()
                }
            }
        }

        val finishFailed = {
            if (completed.compareAndSet(false, true)) {
                cleanup()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    onFailed()
                }
            }
        }

        val tvMessage = TextView(activity).apply {
            text = activity.getString(R.string.ad_dl_prompt, REQUIRED_WAIT_SECONDS)
            textSize = 15f
            setTextColor(
                MaterialColors.getColor(
                    activity,
                    com.google.android.material.R.attr.colorOnSurface,
                    Color.WHITE,
                )
            )
            setPadding(64, 32, 64, 16)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(tvMessage)
            .setCancelable(false)
            .setPositiveButton(activity.getString(R.string.ad_dl_btn_open), null)
            .setNegativeButton(activity.getString(R.string.btn_cancel)) { _, _ -> finishFailed() }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialogRef = dialog

        val openBrowser = {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DIRECT_LINK_URL)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                waitingForBrowser.set(true)
                pauseStartedAt = SystemClock.elapsedRealtime()
                tvMessage.text = activity.getString(R.string.ad_dl_waiting, REQUIRED_WAIT_SECONDS)
                activity.startActivity(intent)
            } catch (_: Throwable) {
                Toast.makeText(
                    activity,
                    activity.getString(R.string.ad_dl_open_error),
                    Toast.LENGTH_LONG,
                ).show()
                finishFailed()
            }
        }

        val observer = LifecycleEventObserver { _, event ->
            if (completed.get() || !waitingForBrowser.get()) return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    if (pauseStartedAt == 0L) {
                        pauseStartedAt = SystemClock.elapsedRealtime()
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (pauseStartedAt > 0L) {
                        accumulatedAwayMs += (SystemClock.elapsedRealtime() - pauseStartedAt)
                            .coerceAtLeast(0L)
                        pauseStartedAt = 0L
                    }
                    if (accumulatedAwayMs >= requiredMs) {
                        mainHandler.post { finishSuccess() }
                    } else {
                        val doneSec = (accumulatedAwayMs / 1000L).toInt()
                        val leftSec = ((requiredMs - accumulatedAwayMs + 999L) / 1000L).toInt()
                        tvMessage.text = activity.getString(
                            R.string.ad_dl_short,
                            doneSec,
                            leftSec,
                            REQUIRED_WAIT_SECONDS,
                        )
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.text =
                            activity.getString(R.string.ad_dl_btn_reopen)
                    }
                }
                else -> Unit
            }
        }
        observerRef = observer
        lifecycleOwner?.lifecycle?.addObserver(observer)

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                openBrowser()
            }
        }
        dialog.setOnDismissListener {
            if (!completed.get()) {
                finishFailed()
            }
        }

        try {
            dialog.show()
        } catch (_: Throwable) {
            finishFailed()
        }
    }

    /**
     * Two-step ad flow:
     * 1) Vignette (12557532) — 30s in-app WebView
     * 2) DirectLink / SmartLink (12601001) — 30s in external browser
     * If step 1 finishes and step 2 is cancelled/fails, [onCompleteFirstOnly] fires so the user
     * still receives the 6-hour base session.
     */
    fun showDoubleAdThenRun(
        activity: Activity,
        onCompleteBoth: () -> Unit,
        onCompleteFirstOnly: () -> Unit,
        onFailed: () -> Unit,
    ) {
        showRequiredAdThenRun(
            activity = activity,
            title = activity.getString(R.string.ad_title_step1),
            useDirectLink = false,
            continueLabel = activity.getString(R.string.ad_btn_go_step2),
            onSuccess = {
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) {
                        onCompleteFirstOnly()
                        return@post
                    }
                    showRequiredAdThenRun(
                        activity = activity,
                        title = activity.getString(R.string.ad_title_step2),
                        useDirectLink = true,
                        continueLabel = activity.getString(R.string.ad_btn_activate_12h),
                        onSuccess = onCompleteBoth,
                        onFailed = onCompleteFirstOnly,
                    )
                }
            },
            onFailed = onFailed,
        )
    }

    /**
     * Kept for simple in-app clicks on the bottom banner.
     */
    private fun showInAppPageDialog(
        activity: Activity,
        url: String,
        title: String,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val finished = AtomicBoolean(false)
        val dialog = Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.WHITE))

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(Color.WHITE)
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(32, 24, 20, 24)
            setBackgroundColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val tvTitle = TextView(activity).apply {
            text = title
            textSize = 15f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnClose = MaterialButton(activity).apply {
            text = activity.getString(R.string.ad_btn_close_x)
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#374151"))
        }

        topBar.addView(tvTitle)
        topBar.addView(btnClose)

        val container = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            setBackgroundColor(Color.parseColor("#F9FAFB"))
        }

        val webView = WebView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        configureWebView(webView, onNavigateHttp = { next -> webView.loadUrl(next) })
        container.addView(webView)

        root.addView(topBar)
        root.addView(container)
        dialog.setContentView(root)
        dialog.setCancelable(true)

        val finishOnce = {
            if (finished.compareAndSet(false, true)) {
                try {
                    webView.stopLoading()
                    webView.loadUrl("about:blank")
                    webView.destroy()
                } catch (_: Throwable) {}
            }
        }

        btnClose.setOnClickListener {
            try { dialog.dismiss() } catch (_: Throwable) {}
            finishOnce()
        }
        dialog.setOnDismissListener { finishOnce() }

        try {
            dialog.show()
            webView.loadUrl(url)
        } catch (_: Throwable) {
            finishOnce()
        }
    }
}
