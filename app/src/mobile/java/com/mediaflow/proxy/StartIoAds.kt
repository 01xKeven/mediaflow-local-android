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
import java.util.concurrent.atomic.AtomicBoolean

object StartIoAds {
    private const val TAG = "StartIoAds"
    private const val APP_ID = "211264258"
    private const val LOAD_TIMEOUT_MS = 4_500L

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var preloadedRewarded: StartAppAd? = null
    private var preloadReady = false
    private var preloading = false

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        try {
            // Only show an ad when the user taps "Activar MediaFlow" — disable
            // automatic return/splash ads so the app never interrupts on open.
            StartAppSDK.initParams(context.applicationContext, APP_ID)
                .setReturnAdsEnabled(false)
                .init()
            StartAppAd.disableSplash()
            preload(context.applicationContext)
        } catch (t: Throwable) {
            Log.w(TAG, "Start.io init failed", t)
        }
    }

    fun preload(context: Context) {
        if (preloading || preloadReady) return
        val appCtx = context.applicationContext
        preloading = true
        try {
            val ad = StartAppAd(appCtx)
            ad.loadAd(StartAppAd.AdMode.REWARDED_VIDEO, object : AdEventListener {
                override fun onReceiveAd(adObj: Ad) {
                    preloadedRewarded = ad
                    preloadReady = true
                    preloading = false
                    Log.d(TAG, "Rewarded video preloaded")
                }

                override fun onFailedToReceiveAd(adObj: Ad?) {
                    preloadedRewarded = null
                    preloadReady = false
                    preloading = false
                    Log.d(TAG, "Rewarded preload failed: ${adObj?.errorMessage}")
                }
            })
        } catch (t: Throwable) {
            preloadedRewarded = null
            preloadReady = false
            preloading = false
            Log.w(TAG, "Rewarded preload threw", t)
        }
    }

    /**
     * Shows the longest available Start.io ad (Rewarded Video 15-30s, falling back
     * to a standard full-screen interstitial if no rewarded video is available).
     * Always invokes [onComplete] exactly once on the main thread, even if the ad
     * fails to load or times out, so MediaFlow is never blocked from starting.
     */
    fun showLongestAdThenRun(activity: Activity, onComplete: () -> Unit) {
        val finished = AtomicBoolean(false)
        val finishOnce = {
            if (finished.compareAndSet(false, true)) {
                mainHandler.post {
                    onComplete()
                    preload(activity.applicationContext)
                }
            }
        }

        if (activity.isFinishing || activity.isDestroyed) {
            finishOnce()
            return
        }

        val readyAd = if (preloadReady) preloadedRewarded else null
        if (readyAd != null) {
            preloadedRewarded = null
            preloadReady = false
            showAdWithListener(readyAd, finishOnce)
            return
        }

        // Not preloaded yet: load Rewarded Video with a short safety timeout.
        val timeoutRunnable = Runnable {
            Log.d(TAG, "Ad load timed out, starting proxy")
            finishOnce()
        }
        mainHandler.postDelayed(timeoutRunnable, LOAD_TIMEOUT_MS)

        try {
            val rewarded = StartAppAd(activity)
            rewarded.loadAd(StartAppAd.AdMode.REWARDED_VIDEO, object : AdEventListener {
                override fun onReceiveAd(ad: Ad) {
                    if (finished.get()) return
                    mainHandler.removeCallbacks(timeoutRunnable)
                    showAdWithListener(rewarded, finishOnce)
                }

                override fun onFailedToReceiveAd(ad: Ad?) {
                    if (finished.get()) return
                    Log.d(TAG, "Rewarded failed (${ad?.errorMessage}), trying interstitial fallback")
                    tryInterstitialFallback(activity, timeoutRunnable, finished, finishOnce)
                }
            })
        } catch (t: Throwable) {
            mainHandler.removeCallbacks(timeoutRunnable)
            Log.w(TAG, "Error loading rewarded video", t)
            finishOnce()
        }
    }

    private fun tryInterstitialFallback(
        activity: Activity,
        timeoutRunnable: Runnable,
        finished: AtomicBoolean,
        finishOnce: () -> Unit,
    ) {
        try {
            val interstitial = StartAppAd(activity)
            interstitial.loadAd(StartAppAd.AdMode.AUTOMATIC, object : AdEventListener {
                override fun onReceiveAd(ad: Ad) {
                    if (finished.get()) return
                    mainHandler.removeCallbacks(timeoutRunnable)
                    showAdWithListener(interstitial, finishOnce)
                }

                override fun onFailedToReceiveAd(ad: Ad?) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    Log.d(TAG, "Interstitial fallback failed: ${ad?.errorMessage}")
                    finishOnce()
                }
            })
        } catch (t: Throwable) {
            mainHandler.removeCallbacks(timeoutRunnable)
            finishOnce()
        }
    }

    private fun showAdWithListener(ad: StartAppAd, finishOnce: () -> Unit) {
        try {
            val shown = ad.showAd(object : AdDisplayListener {
                override fun adHidden(adObj: Ad) {
                    finishOnce()
                }

                override fun adDisplayed(adObj: Ad) {
                    Log.d(TAG, "Ad displayed")
                }

                override fun adClicked(adObj: Ad) {}

                override fun adNotDisplayed(adObj: Ad) {
                    Log.d(TAG, "Ad not displayed")
                    finishOnce()
                }
            })
            if (!shown) {
                finishOnce()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "showAd threw", t)
            finishOnce()
        }
    }
}
