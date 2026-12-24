package com.mediaflow.proxy

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Message
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import java.util.concurrent.atomic.AtomicBoolean

object MonetagAds {
    private const val BASE_URL = "https://01xkeven.github.io/"
    private const val MONETAG_META = """<meta name="monetag" content="60e2544511ef998616ed86f41e4c5197">"""
    private const val ZONE_IN_PAGE_PUSH = "12557531"
    private const val SRC_IN_PAGE_PUSH = "https://nap5k.com/tag.min.js"
    private const val ZONE_VIGNETTE = "12557532"
    private const val SRC_VIGNETTE = "https://n6wxm.com/vignette.min.js"
    private const val ZONE_ONCLICK = "12557562"
    private const val ONCLICK_PAGE_URL = "https://01xkeven.github.io/onclick.html"

    /**
     * Opens the verified Onclick (Popunder) page (zone 12557562) in the external browser (Chrome)
     * so Monetag tracks and pays the impression cleanly. Returns true if a browser was launched.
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

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private fun buildAdHtml(zone: String, src: String, title: String): String = """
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
              background: transparent;
              overflow-x: hidden;
              font-family: system-ui, -apple-system, sans-serif;
            }
            .placeholder {
              display: flex;
              align-items: center;
              justify-content: center;
              min-height: 100px;
              color: #9aa0a6;
              font-size: 12px;
              text-align: center;
              padding: 8px;
            }
          </style>
        </head>
        <body>
          <div class="placeholder">Espacio patrocinado</div>
          <script>(function(s){s.dataset.zone='$zone',s.src='$src'})([document.documentElement, document.body].filter(Boolean).pop().appendChild(document.createElement('script')))</script>
        </body>
        </html>
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(
        webView: WebView,
        onNavigateHttp: (String) -> Unit,
    ) {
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
                }
                // Always return true so Android never launches Chrome or an external app.
                return true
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
     * Any tap stays inside an internal modal WebView with a close button — never opens Chrome.
     */
    fun loadBanner(activity: Activity, webView: WebView) {
        configureWebView(webView) { url ->
            if (!activity.isFinishing && !activity.isDestroyed) {
                showInAppPageDialog(activity, url, "Anuncio") {}
            }
        }
        webView.loadDataWithBaseURL(
            BASE_URL,
            buildAdHtml(ZONE_IN_PAGE_PUSH, SRC_IN_PAGE_PUSH, "MediaFlow Local"),
            "text/html",
            "UTF-8",
            null,
        )
    }

    /**
     * Shows the Monetag Vignette banner (zone 12557532) inside a clean in-app dialog
     * with a visible close ("✕ Cerrar") button. Never opens an external browser.
     * Always invokes [onClosed] exactly once.
     */
    fun showVignetteFallbackThenRun(activity: Activity, onClosed: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) {
            onClosed()
            return
        }
        showInAppAdDialog(
            activity = activity,
            title = "Anuncio",
            onClosed = onClosed,
            loader = { wv ->
                wv.loadDataWithBaseURL(
                    BASE_URL,
                    buildAdHtml(ZONE_VIGNETTE, SRC_VIGNETTE, "MediaFlow Local"),
                    "text/html",
                    "UTF-8",
                    null,
                )
            },
        )
    }

    private fun showInAppPageDialog(
        activity: Activity,
        url: String,
        title: String,
        onClosed: () -> Unit,
    ) {
        showInAppAdDialog(
            activity = activity,
            title = title,
            onClosed = onClosed,
            loader = { wv -> wv.loadUrl(url) },
        )
    }

    private fun showInAppAdDialog(
        activity: Activity,
        title: String,
        onClosed: () -> Unit,
        loader: (WebView) -> Unit,
    ) {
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

        // Top bar with title + clear close "✕" button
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
            text = "✕ Cerrar"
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
        configureWebView(webView) { url ->
            webView.loadUrl(url)
        }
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
                onClosed()
            }
        }

        btnClose.setOnClickListener {
            try { dialog.dismiss() } catch (_: Throwable) {}
            finishOnce()
        }
        dialog.setOnDismissListener {
            finishOnce()
        }

        try {
            dialog.show()
            loader(webView)
        } catch (_: Throwable) {
            finishOnce()
        }
    }
}
