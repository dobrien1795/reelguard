package com.reelguard.app

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** The home screen: status hero, on/off, counters, setup help and the "capture IDs" tool. */
class MainActivity : Activity() {

    private enum class State { ON, PAUSED, NOT_ACTIVE }

    private lateinit var prefs: Prefs
    private lateinit var budget: ReelTimeBudget

    private lateinit var heroGlow: View
    private lateinit var heroShield: ImageView
    private lateinit var statusTitle: TextView
    private lateinit var statusBody: TextView
    private lateinit var openAccessibility: Button
    private lateinit var toggleCard: View
    private lateinit var toggleHint: TextView
    private lateinit var enabledSwitch: Switch
    private lateinit var exploreCard: View
    private lateinit var exploreHint: TextView
    private lateinit var exploreSwitch: Switch
    private lateinit var budgetCard: View
    private lateinit var budgetHint: TextView
    private lateinit var budgetStatus: TextView
    private lateinit var hardBlockSwitch: Switch
    private lateinit var windowsPerDayInput: EditText
    private lateinit var windowLengthInput: EditText
    private lateinit var statToday: TextView
    private lateinit var statTotal: TextView
    private lateinit var lastDot: View
    private lateinit var lastEvent: TextView
    private lateinit var allowedStat: TextView
    private lateinit var capture: Button
    private lateinit var capturedIds: TextView
    private lateinit var historyView: TextView

    private var shownState: State? = null

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        runOnUiThread { refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        budget = ReelTimeBudget(this)

        heroGlow = findViewById(R.id.heroGlow)
        heroShield = findViewById(R.id.heroShield)
        statusTitle = findViewById(R.id.statusTitle)
        statusBody = findViewById(R.id.statusBody)
        openAccessibility = findViewById(R.id.openAccessibility)
        toggleCard = findViewById(R.id.toggleCard)
        toggleHint = findViewById(R.id.toggleHint)
        enabledSwitch = findViewById(R.id.enabledSwitch)
        exploreCard = findViewById(R.id.exploreCard)
        exploreHint = findViewById(R.id.exploreHint)
        exploreSwitch = findViewById(R.id.exploreSwitch)
        budgetCard = findViewById(R.id.budgetCard)
        budgetHint = findViewById(R.id.budgetHint)
        budgetStatus = findViewById(R.id.budgetStatus)
        hardBlockSwitch = findViewById(R.id.hardBlockSwitch)
        windowsPerDayInput = findViewById(R.id.windowsPerDayInput)
        windowLengthInput = findViewById(R.id.windowLengthInput)
        statToday = findViewById(R.id.statToday)
        statTotal = findViewById(R.id.statTotal)
        lastDot = findViewById(R.id.lastDot)
        lastEvent = findViewById(R.id.lastEvent)
        allowedStat = findViewById(R.id.allowedStat)
        capture = findViewById(R.id.capture)
        capturedIds = findViewById(R.id.capturedIds)
        historyView = findViewById(R.id.history)

        val openA11y = View.OnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Find ReelGuard in the list and turn it on", Toast.LENGTH_LONG).show()
        }
        openAccessibility.setOnClickListener(openA11y)
        findViewById<Button>(R.id.openAccessibility2).setOnClickListener(openA11y)

        enabledSwitch.setOnCheckedChangeListener { _, checked ->
            if (prefs.enabled != checked) prefs.enabled = checked
        }
        // Tapping anywhere on the card flips the switch too.
        toggleCard.setOnClickListener { enabledSwitch.toggle() }

        exploreSwitch.setOnCheckedChangeListener { _, checked ->
            if (prefs.hideExplore != checked) prefs.hideExplore = checked
        }
        exploreCard.setOnClickListener {
            when {
                // While Explore is unlocked, tapping the card locks it again straight away.
                prefs.exploreUnlocked -> {
                    prefs.exploreUnlockedUntil = 0L
                    Toast.makeText(this, "Explore locked again", Toast.LENGTH_SHORT).show()
                }
                exploreSwitch.isEnabled -> exploreSwitch.toggle()
            }
        }

        hardBlockSwitch.setOnCheckedChangeListener { _, checked ->
            if (prefs.hardBlock != checked) prefs.hardBlock = checked
        }

        windowsPerDayInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveBudgetInputs()
        }
        windowLengthInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveBudgetInputs()
        }

        findViewById<View>(R.id.resetCounters).setOnClickListener {
            prefs.resetCounters()
            Toast.makeText(this, "Counters reset", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.openAppInfo).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", packageName, null))
            )
        }

        setupExpandable(R.id.setupHeader, R.id.setupBody, R.id.setupChevron)
        setupExpandable(R.id.fixHeader, R.id.fixBody, R.id.fixChevron)

        capture.setOnClickListener {
            if (prefs.captureRequested) {
                prefs.captureRequested = false
            } else {
                prefs.capturedIds = ""
                prefs.captureRequested = true
                val launch = packageManager.getLaunchIntentForPackage(Rules.INSTAGRAM)
                if (launch != null) {
                    Toast.makeText(this, "Go to the screen that isn't detected, then come back", Toast.LENGTH_LONG).show()
                    startActivity(launch)
                } else {
                    Toast.makeText(this, "Instagram isn't installed", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // Keeps the "unlocked · N min left" text current while the screen is open.
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            exploreCard.postDelayed(this, 15_000L)
        }
    }

    override fun onResume() {
        super.onResume()
        exploreCard.postDelayed(ticker, 15_000L)
        // Coming back from Instagram ends a capture; the last screen you were on is kept.
        if (prefs.captureRequested) prefs.captureRequested = false
        prefs.registerListener(prefListener)
        refresh()
    }

    override fun onPause() {
        exploreCard.removeCallbacks(ticker)
        prefs.unregisterListener(prefListener)
        super.onPause()
    }

    private fun setupExpandable(headerId: Int, bodyId: Int, chevronId: Int) {
        val body = findViewById<View>(bodyId)
        val chevron = findViewById<View>(chevronId)
        findViewById<View>(headerId).setOnClickListener {
            val open = body.visibility != View.VISIBLE
            body.visibility = if (open) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (open) 90f else 0f).setDuration(180).start()
        }
    }

    private fun saveBudgetInputs() {
        val w = windowsPerDayInput.text.toString().toIntOrNull()
        if (w != null && w != prefs.windowsPerDay) prefs.windowsPerDay = w
        val m = windowLengthInput.text.toString().toIntOrNull()
        if (m != null) {
            val ms = m * 60_000L
            if (ms != prefs.windowLengthMs) prefs.windowLengthMs = ms
        }
    }

    private fun refresh() {
        val state = when {
            !isServiceEnabled() -> State.NOT_ACTIVE
            !prefs.enabled -> State.PAUSED
            else -> State.ON
        }
        renderHero(state)

        val blocking = prefs.enabled
        if (enabledSwitch.isChecked != blocking) enabledSwitch.isChecked = blocking
        toggleHint.text = if (blocking) "On" else "Paused · Reels work normally"

        val hideExplore = prefs.hideExplore
        if (exploreSwitch.isChecked != hideExplore) exploreSwitch.isChecked = hideExplore
        exploreSwitch.isEnabled = blocking
        exploreCard.alpha = if (blocking) 1f else 0.5f
        val unlockedMs = prefs.exploreUnlockedUntil - System.currentTimeMillis()
        exploreHint.text = when {
            !blocking -> "Paused with Block Reels"
            hideExplore && unlockedMs > 0 -> {
                val min = ((unlockedMs + 59_999L) / 60_000L).coerceAtLeast(1)
                "Unlocked · $min min left · tap to lock"
            }
            hideExplore -> "Grid hidden · search still works"
            else -> "Off · Explore grid is visible"
        }

        budget.resetIfNewDay()
        if (hardBlockSwitch.isChecked != prefs.hardBlock) hardBlockSwitch.isChecked = prefs.hardBlock
        budgetCard.alpha = if (blocking) 1f else 0.5f
        hardBlockSwitch.isEnabled = blocking
        windowsPerDayInput.isEnabled = blocking && !prefs.hardBlock
        windowLengthInput.isEnabled = blocking && !prefs.hardBlock

        if (windowsPerDayInput.text.toString() != prefs.windowsPerDay.toString()) {
            windowsPerDayInput.setText(prefs.windowsPerDay.toString())
        }
        val lenMin = (prefs.windowLengthMs / 60_000L).toInt()
        if (windowLengthInput.text.toString() != lenMin.toString()) {
            windowLengthInput.setText(lenMin.toString())
        }

        budgetHint.text = if (prefs.hardBlock) {
            "Blocked completely"
        } else {
            "${prefs.windowsPerDay} × $lenMin min per day"
        }

        budgetStatus.text = when {
            !blocking -> "Paused with Block Reels"
            prefs.hardBlock -> "Reels feed is blocked unconditionally"
            budget.coolingDown -> {
                val m = ((budget.cooldownRemainingMs + 59_999L) / 60_000L).coerceAtLeast(1)
                "Cooldown — next window in $m min"
            }
            budget.openWindowRemainingMs > 0L -> {
                val s = (budget.openWindowRemainingMs / 1000L).coerceAtLeast(0)
                "Window open — ${s / 60}m ${s % 60}s left · ${budget.windowsLeft} window(s) after this"
            }
            budget.windowsLeft > 0 -> "${budget.windowsLeft} window(s) left today"
            else -> "No windows left today"
        }

        statToday.text = prefs.todayBlocked.toString()
        statTotal.text = prefs.blockedCount.toString()
        val allowed = prefs.allowedCount
        allowedStat.text = if (allowed == 1) "1 shared reel allowed" else "$allowed shared reels allowed"
        val last = prefs.lastEvent
        lastEvent.text = if (last.isEmpty()) "Nothing blocked yet" else last
        lastDot.alpha = if (last.isEmpty()) 0.3f else 1f

        capture.text = if (prefs.captureRequested) "Waiting for Instagram… (tap to cancel)" else "Capture Instagram screen IDs"
        val history = prefs.history
        historyView.text = if (history.isEmpty()) "Nothing yet" else history

        val ids = prefs.capturedIds
        capturedIds.text = ids
        capturedIds.visibility = if (ids.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun renderHero(state: State) {
        val accent = getColor(R.color.accent)
        val muted = getColor(R.color.text_muted)

        statusTitle.text = when (state) {
            State.ON -> "Reels blocked"
            State.PAUSED -> "Paused"
            State.NOT_ACTIVE -> "Not active"
        }
        statusBody.text = when (state) {
            State.ON -> "Only reels people send you can play — and only that one."
            State.PAUSED -> "Reels aren't being blocked right now. Flip the switch to turn it back on."
            State.NOT_ACTIVE -> "Turn on the ReelGuard accessibility service so it can see when Instagram opens Reels."
        }
        openAccessibility.visibility = if (state == State.NOT_ACTIVE) View.VISIBLE else View.GONE
        toggleCard.visibility = if (state == State.NOT_ACTIVE) View.GONE else View.VISIBLE
        exploreCard.visibility = toggleCard.visibility
        budgetCard.visibility = toggleCard.visibility

        val on = state == State.ON
        heroShield.imageTintList = ColorStateList.valueOf(if (on) accent else muted)
        heroGlow.setBackgroundResource(if (on) R.drawable.glow_on else R.drawable.glow_off)

        if (shownState != null && shownState != state) {
            // Little "pulse" when the state changes.
            heroShield.scaleX = 0.85f
            heroShield.scaleY = 0.85f
            heroShield.animate().scaleX(1f).scaleY(1f).setDuration(220).start()
            heroGlow.alpha = 0f
            heroGlow.animate().alpha(1f).setDuration(260).start()
        }
        shownState = state
    }

    private fun isServiceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        val me = ComponentName(this, ReelGuardService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }
}
