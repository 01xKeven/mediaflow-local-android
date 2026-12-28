package com.mediaflow.proxy

import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Manages the ad-unlocked proxy session (12h) and utility-action ad cooldown (4h)
 * so active daily users generate regular valid impressions without bypassing the gate.
 */
object AdSessionManager {
    private const val PREFS_NAME = "mediaflow_ad_session"
    private const val KEY_SESSION_EXPIRES_AT = "session_expires_at"
    private const val KEY_LAST_AD_COMPLETED_AT = "last_ad_completed_at"

    /** Proxy stays unlocked for 12 hours after a completed ad. */
    const val SESSION_DURATION_MS = 12L * 60L * 60L * 1000L

    /** Cooldown before showing another ad on utility actions (e.g. save & restart). */
    const val UTILITY_COOLDOWN_MS = 4L * 60L * 60L * 1000L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun grantSession(context: Context) {
        val now = System.currentTimeMillis()
        prefs(context).edit()
            .putLong(KEY_SESSION_EXPIRES_AT, now + SESSION_DURATION_MS)
            .putLong(KEY_LAST_AD_COMPLETED_AT, now)
            .apply()
    }

    fun markAdCompleted(context: Context) {
        val now = System.currentTimeMillis()
        prefs(context).edit()
            .putLong(KEY_LAST_AD_COMPLETED_AT, now)
            .putLong(KEY_SESSION_EXPIRES_AT, now + SESSION_DURATION_MS)
            .apply()
    }

    fun isSessionActive(context: Context): Boolean {
        return remainingMs(context) > 0L
    }

    fun remainingMs(context: Context): Long {
        val expiresAt = prefs(context).getLong(KEY_SESSION_EXPIRES_AT, 0L)
        return (expiresAt - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    fun remainingFormatted(context: Context): String {
        val ms = remainingMs(context)
        if (ms <= 0L) return "0m"
        val hours = TimeUnit.MILLISECONDS.toHours(ms)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(ms) % 60
        return if (hours > 0) "${hours}h ${minutes}m" else "${minutes.coerceAtLeast(1)}m"
    }

    fun shouldShowUtilityAd(context: Context): Boolean {
        val lastAt = prefs(context).getLong(KEY_LAST_AD_COMPLETED_AT, 0L)
        return (System.currentTimeMillis() - lastAt) >= UTILITY_COOLDOWN_MS
    }
}
