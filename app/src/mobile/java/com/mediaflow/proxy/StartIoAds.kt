package com.mediaflow.proxy

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.startapp.sdk.adsbase.Ad
import com.startapp.sdk.adsbase.StartAppAd
import com.startapp.sdk.adsbase.StartAppSDK
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener
import com.startapp.sdk.adsbase.adlisteners.AdEventListener
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

object StartIoAds {
    private const val TAG = "StartIoAds"
    private const val APP_ID = "211264258"
    private const val LOAD_TIMEOUT_MS = 4_500L

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingLogs = CopyOnWriteArrayList<String>()

    @Volatile
    private var logSink: ((String) -> Unit)? = null

    private var preloadedRewarded: StartAppAd? = null
    private var preloadReady = false
    private var preloading = false

    fun setLogSink(sink: ((String) -> Unit)?) {
        logSink = sink
        if (sink != null && pendingLogs.isNotEmpty()) {
            val buffered = pendingLogs.toList()
            pendingLogs.clear()
            mainHandler.post {
                buffered.forEach { sink(it) }
            }
        }
    }

    private fun log(msg: String) {
        val line = "ads: $msg"
        Log.d(TAG, line)
        val sink = logSink
        if (sink != null) {
            mainHandler.post { sink(line) }
        } else {
            pendingLogs.add(line)
        }
    }

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        log("init start appId=$APP_ID pkg=${appCtx.packageName} sdk=5.2.0 testMode=false")
        try {
            // Only show an ad when the user taps "Activar MediaFlow" — disable
            // automatic return/splash ads so the app never interrupts on open.
            StartAppSDK.initParams(appCtx, APP_ID)
                .setReturnAdsEnabled(false)
                .init()
            StartAppAd.disableSplash()
            log("init ok (returnAds=false, splash=disabled)")
            preload(appCtx)
        } catch (t: Throwable) {
            Log.w(TAG, "Start.io init failed", t)
            log("init FAIL ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun preload(context: Context) {
        if (preloading || preloadReady) {
            log("preload skipped (preloading=$preloading, ready=$preloadReady)")
            return
        }
        val appCtx = context.applicationContext
        preloading = true
        log("preload start mode=REWARDED_VIDEO")
        try {
            val ad = StartAppAd(appCtx)
            ad.loadAd(StartAppAd.AdMode.REWARDED_VIDEO, object : AdEventListener {
                override fun onReceiveAd(adObj: Ad) {
                    preloadedRewarded = ad
                    preloadReady = true
                    preloading = false
                    log("preload OK mode=REWARDED_VIDEO state=${adObj.state}")
                }

                override fun onFailedToReceiveAd(adObj: Ad?) {
                    preloadedRewarded = null
                    preloadReady = false
                    preloading = false
                    log("preload FAIL mode=REWARDED_VIDEO err=${adObj?.errorMessage ?: "null"}")
                }
            })
        } catch (t: Throwable) {
            preloadedRewarded = null
            preloadReady = false
            preloading = false
            Log.w(TAG, "Rewarded preload threw", t)
            log("preload THROW ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun isReady(): Boolean = preloadReady && preloadedRewarded != null

    /**
     * Shows a Start.io ad ONLY if a preloaded ad is already ready (0ms wait when pending/no fill).
     * Never blocks the caller waiting for a network timeout.
     */
    fun showIfReadyThenRun(activity: Activity, onComplete: (adShown: Boolean) -> Unit) {
        if (!isReady() || activity.isFinishing || activity.isDestroyed) {
            onComplete(false)
            preload(activity.applicationContext)
            return
        }
        showLongestAdThenRun(activity, onComplete)
    }

    /**
     * Shows the longest available Start.io ad (Rewarded Video -> Video -> Fullpage -> Automatic).
     * Always invokes [onComplete] exactly once on the main thread, even if the ad
     * fails to load or times out, so MediaFlow is never blocked from starting.
     */
    fun showLongestAdThenRun(activity: Activity, onComplete: (adShown: Boolean) -> Unit) {
        val finished = AtomicBoolean(false)
        val displayed = AtomicBoolean(false)
        val finishOnce = { reason: String ->
            if (finished.compareAndSet(false, true)) {
                val wasShown = displayed.get()
                log("done reason=$reason adShown=$wasShown")
                mainHandler.post {
                    onComplete(wasShown)
                    preload(activity.applicationContext)
                }
            }
        }

        if (activity.isFinishing || activity.isDestroyed) {
            finishOnce("activity_finishing")
            return
        }

        val readyAd = if (preloadReady) preloadedRewarded else null
        log("tap Activar (preloadReady=$preloadReady, hasObj=${readyAd != null})")
        if (readyAd != null) {
            preloadedRewarded = null
            preloadReady = false
            log("showing preloaded REWARDED_VIDEO")
            showAdWithListener(readyAd, displayed, finishOnce)
            return
        }

        // Not preloaded yet: try modes sequentially with a safety timeout.
        val timeoutRunnable = Runnable {
            log("TIMEOUT (${LOAD_TIMEOUT_MS}ms) sin respuesta")
            finishOnce("timeout")
        }
        mainHandler.postDelayed(timeoutRunnable, LOAD_TIMEOUT_MS)

        val modes = listOf(
            StartAppAd.AdMode.REWARDED_VIDEO,
            StartAppAd.AdMode.VIDEO,
            StartAppAd.AdMode.FULLPAGE,
            StartAppAd.AdMode.AUTOMATIC,
        )
        tryModeAt(activity, modes, 0, timeoutRunnable, finished, displayed, finishOnce)
    }

    private fun tryModeAt(
        activity: Activity,
        modes: List<StartAppAd.AdMode>,
        index: Int,
        timeoutRunnable: Runnable,
        finished: AtomicBoolean,
        displayed: AtomicBoolean,
        finishOnce: (String) -> Unit,
    ) {
        if (finished.get()) return
        if (index >= modes.size) {
            mainHandler.removeCallbacks(timeoutRunnable)
            log("todos los modos fallaron (sin anuncio)")
            finishOnce("all_modes_failed")
            return
        }

        val mode = modes[index]
        log("load start mode=$mode (${index + 1}/${modes.size})")
        try {
            val adObj = StartAppAd(activity)
            adObj.loadAd(mode, object : AdEventListener {
                override fun onReceiveAd(ad: Ad) {
                    if (finished.get()) return
                    mainHandler.removeCallbacks(timeoutRunnable)
                    log("load OK mode=$mode state=${ad.state}")
                    showAdWithListener(adObj, displayed, finishOnce)
                }

                override fun onFailedToReceiveAd(ad: Ad?) {
                    if (finished.get()) return
                    log("load FAIL mode=$mode err=${ad?.errorMessage ?: "null"}")
                    tryModeAt(activity, modes, index + 1, timeoutRunnable, finished, displayed, finishOnce)
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "Error loading mode=$mode", t)
            log("load THROW mode=$mode ${t.javaClass.simpleName}: ${t.message}")
            tryModeAt(activity, modes, index + 1, timeoutRunnable, finished, displayed, finishOnce)
        }
    }

    private fun showAdWithListener(
        ad: StartAppAd,
        displayed: AtomicBoolean,
        finishOnce: (String) -> Unit,
    ) {
        try {
            val shown = ad.showAd(object : AdDisplayListener {
                override fun adHidden(adObj: Ad) {
                    log("callback adHidden")
                    finishOnce("ad_hidden")
                }

                override fun adDisplayed(adObj: Ad) {
                    displayed.set(true)
                    log("callback adDisplayed")
                }

                override fun adClicked(adObj: Ad) {
                    log("callback adClicked")
                }

                override fun adNotDisplayed(adObj: Ad) {
                    log("callback adNotDisplayed err=${adObj.errorMessage ?: "null"}")
                    finishOnce("ad_not_displayed")
                }
            })
            log("showAd() returned=$shown")
            if (!shown) {
                finishOnce("show_returned_false")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "showAd threw", t)
            log("showAd THROW ${t.javaClass.simpleName}: ${t.message}")
            finishOnce("show_exception")
        }
    }
}
