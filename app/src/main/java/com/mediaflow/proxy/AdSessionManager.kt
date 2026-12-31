package com.mediaflow.proxy

import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Manages the ad-unlocked proxy session (6h for 1 ad, 12h for 2 ads / max cap)
 * and utility-action ad cooldown (4h) so active users generate valid impressions
 * without bypassing the gate.
 */
object AdSessionManager {
    private const val PREFS_NAME = "mediaflow_ad_session"
    private const val KEY_SESSION_EXPIRES_AT = "session_expires_at"
    private const val KEY_PENDING_DURATION_MS = "pending_duration_ms"
    private const val KEY_LAST_AD_COMPLETED_AT = "last_ad_completed_at"
    private const val KEY_LAST_AD_FORMAT = "last_ad_format"

    const val FORMAT_VIGNETTE = "vignette"
    const val FORMAT_DIRECTLINK = "directlink"

    /** Single ad grants 6 hours of proxy access. */
    const val BASE_SESSION_DURATION_MS = 6L * 60L * 60L * 1000L

    /** Two ads (or extending with +6h) cap the session at 12 hours. */
    const val MAX_SESSION_DURATION_MS = 12L * 60L * 60L * 1000L

    /** Keep legacy constant name pointing to the base session duration. */
    const val SESSION_DURATION_MS = BASE_SESSION_DURATION_MS

    /** Only offer the "+6h" extend button when at least 30m below the 12h cap. */
    private const val EXTEND_THRESHOLD_MS = MAX_SESSION_DURATION_MS - 30L * 60L * 1000L

    /** Cooldown before showing another ad on utility actions (e.g. save & restart). */
    const val UTILITY_COOLDOWN_MS = 4L * 60L * 60L * 1000L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Stores the earned duration WITHOUT starting the countdown yet.
     * Call [commitPendingSession] once the proxy/tunnel is actually connected.
     */
    fun grantPendingSession(
        context: Context,
        durationMs: Long = BASE_SESSION_DURATION_MS,
        lastFormat: String = FORMAT_VIGNETTE,
    ) {
        val now = System.currentTimeMillis()
        val capped = durationMs.coerceIn(BASE_SESSION_DURATION_MS, MAX_SESSION_DURATION_MS)
        prefs(context).edit()
            .putLong(KEY_SESSION_EXPIRES_AT, 0L)
            .putLong(KEY_PENDING_DURATION_MS, capped)
            .putLong(KEY_LAST_AD_COMPLETED_AT, now)
            .putString(KEY_LAST_AD_FORMAT, lastFormat)
            .apply()
    }

    /**
     * Starts the session countdown from [now] if a pending session exists.
     * Returns true if a pending session was committed.
     */
    fun commitPendingSession(context: Context): Boolean {
        val p = prefs(context)
        val pending = p.getLong(KEY_PENDING_DURATION_MS, 0L)
        if (pending <= 0L) return false
        val now = System.currentTimeMillis()
        val capped = pending.coerceIn(BASE_SESSION_DURATION_MS, MAX_SESSION_DURATION_MS)
        p.edit()
            .putLong(KEY_SESSION_EXPIRES_AT, now + capped)
            .putLong(KEY_PENDING_DURATION_MS, 0L)
            .apply()
        return true
    }

    fun pendingDurationMs(context: Context): Long {
        return prefs(context).getLong(KEY_PENDING_DURATION_MS, 0L).coerceAtLeast(0L)
    }

    fun grantSession(
        context: Context,
        durationMs: Long = BASE_SESSION_DURATION_MS,
        lastFormat: String = FORMAT_VIGNETTE,
    ) {
        val now = System.currentTimeMillis()
        val capped = durationMs.coerceIn(BASE_SESSION_DURATION_MS, MAX_SESSION_DURATION_MS)
        prefs(context).edit()
            .putLong(KEY_SESSION_EXPIRES_AT, now + capped)
            .putLong(KEY_PENDING_DURATION_MS, 0L)
            .putLong(KEY_LAST_AD_COMPLETED_AT, now)
            .putString(KEY_LAST_AD_FORMAT, lastFormat)
            .apply()
    }

    fun extendSession(
        context: Context,
        extraMs: Long = BASE_SESSION_DURATION_MS,
        lastFormat: String? = null,
    ) {
        val now = System.currentTimeMillis()
        val p = prefs(context)
        val currentExpires = p.getLong(KEY_SESSION_EXPIRES_AT, 0L)
        val base = maxOf(now, currentExpires)
        val nextExpires = minOf(now + MAX_SESSION_DURATION_MS, base + extraMs)
        p.edit().apply {
            putLong(KEY_SESSION_EXPIRES_AT, nextExpires)
            putLong(KEY_LAST_AD_COMPLETED_AT, now)
            if (lastFormat != null) putString(KEY_LAST_AD_FORMAT, lastFormat)
            apply()
        }
    }

    fun markAdCompleted(context: Context, lastFormat: String = FORMAT_VIGNETTE) {
        val now = System.currentTimeMillis()
        val p = prefs(context)
        val currentExpires = p.getLong(KEY_SESSION_EXPIRES_AT, 0L)
        val nextExpires = maxOf(currentExpires, now + BASE_SESSION_DURATION_MS)
        p.edit()
            .putLong(KEY_LAST_AD_COMPLETED_AT, now)
            .putLong(KEY_SESSION_EXPIRES_AT, nextExpires)
            .putString(KEY_LAST_AD_FORMAT, lastFormat)
            .apply()
    }

    fun shouldUseDirectLinkForExtend(context: Context): Boolean {
        val last = prefs(context).getString(KEY_LAST_AD_FORMAT, FORMAT_VIGNETTE)
        return last != FORMAT_DIRECTLINK
    }

    fun canExtendSession(context: Context): Boolean {
        val rem = remainingMs(context)
        return rem in 1L until EXTEND_THRESHOLD_MS
    }

    fun isSessionActive(context: Context): Boolean {
        return remainingMs(context) > 0L || pendingDurationMs(context) > 0L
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
