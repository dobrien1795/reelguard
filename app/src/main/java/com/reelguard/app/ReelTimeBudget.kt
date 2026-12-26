package com.reelguard.app

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Daily window budget for the Reels feed.
 *
 * Model:
 *  - You get [windowsPerDay] windows per day, each [windowLengthMs] long.
 *  - A window is cumulative *within itself*: leave Reels after 4 min of a 10 min window,
 *    come back and 6 min remain in that same window. Unused time does NOT carry to the next window.
 *  - When a window hits 0, a cooldown of [windowLengthMs] starts. During cooldown, entering
 *    the Reels feed is blocked. After cooldown, the next window becomes available.
 *  - DM / link single reels never touch this budget.
 *  - Midnight resets windowsUsedToday = 0 and clears any cooldown.
 */
class ReelTimeBudget(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("reelguard_budget", Context.MODE_PRIVATE)

    // ---- user settings (written from MainActivity) ----
    var windowsPerDay: Int
        get() = sp.getInt(KEY_WINDOWS_PER_DAY, 3)
        set(v) = sp.edit().putInt(KEY_WINDOWS_PER_DAY, v.coerceIn(1, 20)).apply()

    var windowLengthMs: Long
        get() = sp.getLong(KEY_WINDOW_LENGTH_MS, 10 * 60_000L)
        set(v) = sp.edit().putLong(KEY_WINDOW_LENGTH_MS, v.coerceIn(60_000L, 120 * 60_000L)).apply()

    /** When true, the Reels feed is blocked unconditionally; budget and cooldown are ignored. */
    var hardBlock: Boolean
        get() = sp.getBoolean(KEY_HARD_BLOCK, false)
        set(v) = sp.edit().putBoolean(KEY_HARD_BLOCK, v).apply()

    // ---- daily state ----
    private var date: String
        get() = sp.getString(KEY_DATE, "") ?: ""
        set(v) = sp.edit().putString(KEY_DATE, v).apply()

    private var windowsUsed: Int
        get() = sp.getInt(KEY_WINDOWS_USED, 0)
        set(v) = sp.edit().putInt(KEY_WINDOWS_USED, v).apply()

    /** Remaining ms in the currently open window (0 = no window open). */
    private var windowRemainingMs: Long
        get() = sp.getLong(KEY_WINDOW_REMAINING_MS, 0L)
        set(v) = sp.edit().putLong(KEY_WINDOW_REMAINING_MS, v).apply()

    /** Wall-clock ms when cooldown ends (0 = not cooling down). */
    private var cooldownUntil: Long
        get() = sp.getLong(KEY_COOLDOWN_UNTIL, 0L)
        set(v) = sp.edit().putLong(KEY_COOLDOWN_UNTIL, v).apply()

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** Resets daily counters if the date changed. Safe to call often. */
    fun resetIfNewDay() {
        val t = today()
        if (date != t) {
            date = t
            windowsUsed = 0
            windowRemainingMs = 0L
            cooldownUntil = 0L
        }
    }

    // ---- queries used by the service and UI ----

    /** True while a cooldown is active. */
    val coolingDown: Boolean
        get() = cooldownUntil > System.currentTimeMillis()

    /** Ms remaining in the active cooldown (0 if not cooling down). */
    val cooldownRemainingMs: Long
        get() = (cooldownUntil - System.currentTimeMillis()).coerceAtLeast(0L)

    /** Windows left today (not counting the currently open one if any). */
    val windowsLeft: Int
        get() = (windowsPerDay - windowsUsed).coerceAtLeast(0)

    /** Remaining ms in the currently open window, or 0. */
    val openWindowRemainingMs: Long
        get() = windowRemainingMs

    /**
     * Called when the user enters the Reels feed (not DM/link).
     * Returns true if a window is available (opening one if needed) and the user may proceed.
     * Returns false if blocked — caller should show [blockReason] and press Back.
     */
    fun tryEnterReels(): Boolean {
        resetIfNewDay()
        if (hardBlock) return false
        if (coolingDown) return false
        if (windowRemainingMs > 0L) return true           // continue the open window
        if (windowsUsed >= windowsPerDay) return false    // out of windows for today
        // Open a new window.
        windowsUsed++
        windowRemainingMs = windowLengthMs
        return true
    }

    /** Decrement the open window by [deltaMs]. Call periodically while in Reels. */
    fun consume(deltaMs: Long) {
        if (windowRemainingMs <= 0L) return
        windowRemainingMs = (windowRemainingMs - deltaMs).coerceAtLeast(0L)
    }

    /** Call when the window reaches 0: starts a cooldown equal to one window length. */
    fun onWindowExhausted() {
        windowRemainingMs = 0L
        cooldownUntil = System.currentTimeMillis() + windowLengthMs
    }

    /** Human-readable reason when [tryEnterReels] returned false. */
    fun blockReason(): String = when {
        hardBlock -> "Reels are blocked"
        coolingDown -> {
            val m = ((cooldownRemainingMs + 59_999L) / 60_000L).coerceAtLeast(1)
            "Reels time is up — next window in $m min"
        }
        else -> "No Reels windows left today"
    }

    companion object {
        private const val KEY_WINDOWS_PER_DAY = "windows_per_day"
        private const val KEY_WINDOW_LENGTH_MS = "window_length_ms"
        private const val KEY_HARD_BLOCK = "hard_block"
        private const val KEY_DATE = "budget_date"
        private const val KEY_WINDOWS_USED = "windows_used"
        private const val KEY_WINDOW_REMAINING_MS = "window_remaining_ms"
        private const val KEY_COOLDOWN_UNTIL = "cooldown_until"
    }
}
