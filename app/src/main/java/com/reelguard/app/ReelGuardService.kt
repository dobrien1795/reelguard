package com.reelguard.app

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import kotlin.math.abs

/**
 * The blocker.
 *
 * Rules:
 *  - Reels player opened from the Reels tab / feed → press Back unless a time window is open.
 *  - Reels opened from a DM or a link → allowed for that ONE reel; swiping to the next is blocked.
 *  - Reels opened from Explore → blocked (same as the Reels tab).
 *  - The Reels feed has a daily window budget (see ReelTimeBudget). DM/link reels never touch it.
 */
class ReelGuardService : AccessibilityService() {

    private lateinit var prefs: Prefs
    private lateinit var overlay: Overlay
    private lateinit var exploreCover: ExploreCover
    private lateinit var budget: ReelTimeBudget

    // ---- which app is in front ----
    private var instagramInFront = false
    private var lastOtherApp: String? = null
    private var instagramEnteredAt = 0L
    private var launcherPackages: Set<String> = emptySet()
    private var keyboardPackages: Set<String> = emptySet()

    // ---- where you are inside Instagram ----
    private var cameFromDm = false
    private var lastScreen = "unknown"
    private var freshFromOutside = false

    // ---- Reels player session ----
    private var inViewer = false
    private var allowedSession = false
    private var viewerEnteredAt = 0L
    private var baselineIndex = -1
    private var scrolledPx = 0

    // ---- Search page ----
    private var onSearchPage = false
    private var searchTabSelected = false
    private var keepCoverUntil = 0L
    private var wasUnlocked = false
    private val handler = Handler(Looper.getMainLooper())
    private val relockCheck = Runnable { if (instagramInFront) checkScreen(SystemClock.uptimeMillis()) }

    // ---- time budget ticker ----
    private val budgetTick = object : Runnable {
        override fun run() {
            if (!inViewer || !allowedSession) return
            budget.consume(BUDGET_TICK_MS)
            if (budget.openWindowRemainingMs <= 0L) {
                budget.onWindowExhausted()
                prefs.log("Reels window exhausted — cooldown started")
                allowedSession = false
                block(SystemClock.uptimeMillis(), "Reels time is up", "Reels time is up")
            } else {
                handler.postDelayed(this, BUDGET_TICK_MS)
            }
        }
    }

    // ---- timing ----
    private var lastCheckAt = 0L
    private var lastBackAt = 0L
    private var backStreak = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs(this)
        budget = ReelTimeBudget(this)
        overlay = Overlay(this)
        exploreCover = ExploreCover(this) { unlockExplore() }
        launcherPackages = findLaunchers()
        keyboardPackages = findKeyboards()

        val inFrontNow = rootInActiveWindow?.packageName?.toString()
        if (inFrontNow == Rules.INSTAGRAM) enterInstagram(fromOtherApp = false) else watchInstagramClosely(false)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::prefs.isInitialized) return
        val pkg = event.packageName?.toString() ?: return

        if (pkg != Rules.INSTAGRAM) {
            val maybeSwitch = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || instagramInFront
            if (maybeSwitch && isRealAppSwitch(pkg)) {
                lastOtherApp = pkg
                if (instagramInFront) leaveInstagram()
            }
            return
        }

        val now = SystemClock.uptimeMillis()
        if (!instagramInFront) {
            val from = lastOtherApp
            enterInstagram(fromOtherApp = from != null && from !in launcherPackages && from != packageName)
        }

        if (!prefs.enabled) {
            if (inViewer) endViewerSession()
            exploreCover.hide()
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> handleScroll(event, now)
            AccessibilityEvent.TYPE_VIEW_CLICKED -> handleClick(event, now)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> checkScreen(now)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val throttle = if (searchTabSelected) SEARCH_THROTTLE_MS else CONTENT_THROTTLE_MS
                if (now - lastCheckAt >= throttle) checkScreen(now)
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::overlay.isInitialized) overlay.destroy()
        if (::exploreCover.isInitialized) exploreCover.destroy()
        super.onDestroy()
    }

    // ---- foreground tracking ----

    private fun enterInstagram(fromOtherApp: Boolean) {
        instagramInFront = true
        instagramEnteredAt = SystemClock.uptimeMillis()
        freshFromOutside = fromOtherApp
        cameFromDm = false
        lastScreen = if (fromOtherApp) "another app ($lastOtherApp)" else "unknown"
        endViewerSession()
        watchInstagramClosely(true)
    }

    private fun leaveInstagram() {
        instagramInFront = false
        onSearchPage = false
        searchTabSelected = false
        keepCoverUntil = 0L
        exploreCover.hide()
        freshFromOutside = false
        cameFromDm = false
        endViewerSession()
        watchInstagramClosely(false)
    }

    private fun watchInstagramClosely(on: Boolean) {
        val info = serviceInfo ?: return
        val wanted = if (on) EVENTS_IN_INSTAGRAM else EVENTS_OUTSIDE
        if (info.eventTypes != wanted) {
            info.eventTypes = wanted
            serviceInfo = info
        }
    }

    private fun isRealAppSwitch(pkg: String): Boolean {
        if (pkg == "com.android.systemui" || pkg == "android" || pkg in keyboardPackages) return false
        val active = rootInActiveWindow?.packageName?.toString() ?: return false
        return active == pkg
    }

    private fun findLaunchers(): Set<String> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager.queryIntentActivities(home, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { it.activityInfo?.packageName }
            .toSet()
    }

    private fun findKeyboards(): Set<String> {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return emptySet()
        return imm.inputMethodList.map { it.packageName }.toSet()
    }

    // ---- screen checks ----

    private fun checkScreen(now: Long) {
        lastCheckAt = now
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != Rules.INSTAGRAM) return
        val capture = prefs.captureRequested
        val screen = scan(root, capture)

        if (capture) {
            if (screen.ids != null && screen.ids.isNotEmpty()) {
                prefs.capturedIds = buildString {
                    append("Captured ").append(Prefs.timeNow()).append('\n')
                    append("Detected: ").append(screen.describe()).append("\n\n")
                    screen.ids.forEach { append(it).append('\n') }
                }
            }
            endViewerSession()
            exploreCover.hide()
            return
        }

        if (screen.inViewer) {
            onSearchPage = false
            keepCoverUntil = 0L
            exploreCover.hide()
            if (!inViewer) {
                startViewerSession(now, screen)
            } else if (allowedSession && screen.reelsTabSelected) {
                allowedSession = false
                block(now, MSG_OFF, "Blocked the Reels tab")
            } else if (!allowedSession && now - lastBackAt > RETRY_BACK_MS) {
                block(now, MSG_OFF, "Still in Reels – pressed Back again")
            }
        } else {
            if (inViewer) endViewerSession()
            when {
                screen.inDm -> {
                    cameFromDm = true
                    lastScreen = "DM chat"
                }
                screen.tabBarVisible -> {
                    cameFromDm = false
                    lastScreen = "feed / Explore / profile"
                }
            }
            if (screen.tabBarVisible && now - instagramEnteredAt > LINK_GRACE_MS) freshFromOutside = false
            updateExploreCover(screen, now)
        }
    }

    private fun updateExploreCover(screen: Screen, now: Long) {
        val field = screen.searchField
        searchTabSelected = screen.searchTabSelected
        onSearchPage = screen.searchTabSelected && field != null

        val unlocked = prefs.exploreUnlocked
        if (wasUnlocked && !unlocked) {
            prefs.log("Explore locked again")
            if (onSearchPage && prefs.hideExplore) overlay.show("Explore is hidden again")
        }
        wasUnlocked = unlocked

        val coverIt = prefs.hideExplore && !unlocked && onSearchPage && !screen.searchActive
        if (!coverIt || field == null) {
            if (now < keepCoverUntil && !screen.searchActive && !unlocked) return
            exploreCover.hide()
            return
        }
        keepCoverUntil = 0L

        val metrics = resources.displayMetrics
        val fallbackBottom = metrics.heightPixels - (64 * metrics.density).toInt()
        val bottom = screen.tabBarTop?.takeIf { it > field.bottom } ?: fallbackBottom
        val gridArea = Rect(0, field.bottom + 1, metrics.widthPixels, bottom)
        val cornerArea = Rect(field.right + (2 * metrics.density).toInt(), statusBarHeight(), metrics.widthPixels, field.bottom + 1)

        val wasShowing = exploreCover.isShowing
        exploreCover.show(gridArea, cornerArea)
        if (!wasShowing) prefs.log("Hid the Explore grid")
    }

    private fun handleClick(event: AccessibilityEvent, now: Long) {
        if (!prefs.hideExplore || prefs.exploreUnlocked) return
        val node = event.source ?: return
        val id = node.viewIdResourceName?.substringAfter(":id/")
        val label = node.contentDescription?.toString()
        val isSearchTab = (id != null && Rules.matches(id, Rules.SEARCH_TAB)) ||
            (label != null && Rules.SEARCH_TAB_LABELS.any { label.equals(it, ignoreCase = true) })
        if (!isSearchTab) return

        val metrics = resources.displayMetrics
        val grid = exploreCover.lastGrid ?: run {
            val tabTop = Rect().also { node.getBoundsInScreen(it) }.top.takeIf { it > 0 }
                ?: (metrics.heightPixels - (64 * metrics.density).toInt())
            Rect(0, statusBarHeight() + (60 * metrics.density).toInt(), metrics.widthPixels, tabTop)
        }
        keepCoverUntil = now + PREEMPT_MS
        onSearchPage = true
        exploreCover.show(grid, exploreCover.lastCorner)
    }

    private fun unlockExplore() {
        val minutes = ExploreCover.UNLOCK_MINUTES
        prefs.exploreUnlockedUntil = System.currentTimeMillis() + minutes * 60_000L
        wasUnlocked = true
        prefs.log("Unlocked Explore for $minutes minutes")
        exploreCover.hide()
        overlay.show("Explore unlocked for $minutes minutes")
        handler.removeCallbacks(relockCheck)
        handler.postDelayed(relockCheck, minutes * 60_000L + 500L)
    }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else (24 * resources.displayMetrics.density).toInt()
    }

    private fun startViewerSession(now: Long, screen: Screen) {
        inViewer = true
        viewerEnteredAt = now
        baselineIndex = -1
        scrolledPx = 0
        backStreak = 0

        val isDmOrLink = !screen.reelsTabSelected && (cameFromDm || freshFromOutside)

        if (isDmOrLink) {
            allowedSession = true
            prefs.incAllowed()
            prefs.log(if (cameFromDm) "Allowed a reel from a DM" else "Allowed a reel from a link")
            return
        }

        // Reels feed / tab / Explore: consult the daily window budget.
        if (budget.tryEnterReels()) {
            allowedSession = true
            prefs.log("Reels window open — ${budget.openWindowRemainingMs / 1000}s left")
            handler.removeCallbacks(budgetTick)
            handler.postDelayed(budgetTick, BUDGET_TICK_MS)
        } else {
            allowedSession = false
            val reason = when {
                budget.hardBlock -> "hardBlock=true"
                budget.coolingDown -> "coolingDown, remaining=${budget.cooldownRemainingMs}"
                budget.windowsLeft <= 0 -> "windowsLeft=${budget.windowsLeft}"
                else -> "unknown"
            }
            block(now, budget.blockReason(), "Blocked Reels ($reason)")
        }
    }

    private fun endViewerSession() {
        handler.removeCallbacks(budgetTick)
        inViewer = false
        allowedSession = false
        baselineIndex = -1
        scrolledPx = 0
        backStreak = 0
    }

    /**
     * Detects a settled reel change. Only counts a scroll when Instagram reports a pager index
     * that actually changed from the baseline. A scroll with no index is never treated as a swipe
     * (avoids misjudging comment scrolling or layout shifts).
     */
    private fun handleScroll(event: AccessibilityEvent, now: Long) {
        if (!inViewer || !allowedSession) return
        if (now - viewerEnteredAt < SETTLE_MS) return

        val sourceId = event.source?.viewIdResourceName?.substringAfter(":id/")
        val fromPager = when {
            sourceId != null -> Rules.matches(sourceId, Rules.REELS_PAGER)
            else -> event.className?.toString()?.contains("ViewPager") == true
        }
        if (!fromPager) return

        val from = event.fromIndex
        val to = event.toIndex
        val moved: Boolean
        val detail: String
        if (from >= 0) {
            if (baselineIndex < 0) baselineIndex = from
            val settled = to < 0 || to == from
            moved = settled && from != baselineIndex
            detail = "reel $baselineIndex → $from"
        } else {
            // No pager index reported: do NOT assume a swipe. This was causing an extra reel
            // to be allowed in DM and Explore.
            moved = false
            detail = "no index"
        }

        if (moved) {
            allowedSession = false
            freshFromOutside = false
            block(now, MSG_SENT, "Stopped a swipe after a shared reel ($detail)")
        }
    }

    private fun block(now: Long, message: String, log: String) {
        if (backStreak >= MAX_BACK_STREAK) {
            if (backStreak == MAX_BACK_STREAK) {
                overlay.show("Couldn't leave Reels – open ReelGuard → Fix detection", 3500L)
                prefs.log("Gave up after $MAX_BACK_STREAK tries – detection may need updating")
                backStreak++
            }
            return
        }
        overlay.show(message)
        if (now - lastBackAt < MIN_BACK_INTERVAL_MS) return
        lastBackAt = now
        backStreak++
        performGlobalAction(GLOBAL_ACTION_BACK)
        prefs.incBlocked()
        prefs.log(log)
    }

    // ---------------------------------------------------------------------------------------------

    private class Screen(
        val inViewer: Boolean,
        val reelsTabSelected: Boolean,
        val inDm: Boolean,
        val tabBarVisible: Boolean,
        val ids: Set<String>?,
        val searchTabSelected: Boolean = false,
        val searchField: Rect? = null,
        val searchActive: Boolean = false,
        val tabBarTop: Int? = null,
    ) {
        fun describe(): String = buildList {
            if (inViewer) add("Reels player")
            if (reelsTabSelected) add("Reels tab selected")
            if (inDm) add("DM chat")
            if (tabBarVisible) add("bottom bar")
            if (searchTabSelected) add(if (searchActive) "Search (typing)" else "Search page")
        }.ifEmpty { listOf("nothing recognised") }.joinToString(", ")
    }

    @Suppress("DEPRECATION")
    private fun scan(root: AccessibilityNodeInfo, collectIds: Boolean): Screen {
        var inViewer = false
        var tabSelected = false
        var inDm = false
        var tabBar = false
        var searchTab = false
        var searchField: Rect? = null
        var searchActive = false
        var tabBarTop: Int? = null
        var anyTabTop: Int? = null
        val ids: MutableSet<String>? = if (collectIds) sortedSetOf() else null

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited++

            val visible = node.isVisibleToUser
            val fullId = node.viewIdResourceName
            if (fullId != null) {
                val id = fullId.substringAfter(":id/")
                ids?.add(id)
                if (visible) {
                    if (Rules.matches(id, Rules.REELS_VIEWER)) inViewer = true
                    if (Rules.matches(id, Rules.DM_THREAD)) inDm = true
                    if (Rules.matches(id, Rules.TAB_BAR)) tabBar = true
                    if (node.isSelected && Rules.matches(id, Rules.REELS_TAB)) tabSelected = true
                    if (node.isSelected && Rules.matches(id, Rules.SEARCH_TAB)) searchTab = true
                    if (id == "tab_bar") {
                        tabBarTop = Rect().also { node.getBoundsInScreen(it) }.top
                    } else if (Rules.matches(id, Rules.TAB_BAR) || Rules.matches(id, Rules.REELS_TAB)) {
                        val top = Rect().also { node.getBoundsInScreen(it) }.top
                        anyTabTop = minOf(anyTabTop ?: top, top)
                    }
                    if (searchField == null && Rules.matches(id, Rules.SEARCH_FIELD)) {
                        searchField = Rect().also { node.getBoundsInScreen(it) }
                        searchActive = isSearchActive(node)
                    }
                    // Explore-grid reels: a player container inside the Explore tab.
                    // If the Explore player IDs match, treat it as the Reels viewer (blocked by default).
                    if (Rules.matches(id, Rules.EXPLORE_REELS)) inViewer = true
                }
            }
            if (visible && searchField == null && node.className?.toString()?.endsWith("EditText") == true) {
                searchField = Rect().also { node.getBoundsInScreen(it) }
                searchActive = isSearchActive(node)
            }
            if (visible && node.isSelected) {
                val label = node.contentDescription?.toString()
                if (label != null) {
                    if (Rules.REELS_TAB_LABELS.any { label.equals(it, ignoreCase = true) }) tabSelected = true
                    if (Rules.SEARCH_TAB_LABELS.any { label.equals(it, ignoreCase = true) }) searchTab = true
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return Screen(
            inViewer = inViewer || tabSelected,
            reelsTabSelected = tabSelected,
            inDm = inDm && !tabBar,
            tabBarVisible = tabBar,
            ids = ids,
            searchTabSelected = searchTab,
            searchField = searchField,
            searchActive = searchActive,
            tabBarTop = tabBarTop ?: anyTabTop,
        )
    }

    private fun isSearchActive(node: AccessibilityNodeInfo): Boolean {
        if (node.isFocused) return true
        if (node.className?.toString()?.endsWith("EditText") != true) return false
        val text = node.text
        return !text.isNullOrBlank() && !node.isShowingHintText
    }

    companion object {
        private const val EVENTS_OUTSIDE = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        private const val EVENTS_IN_INSTAGRAM = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_VIEW_SCROLLED or
            AccessibilityEvent.TYPE_VIEW_CLICKED

        private const val MSG_OFF = "Reels are off"
        private const val MSG_SENT = "That's the one you were sent 👋"

        private const val CONTENT_THROTTLE_MS = 300L
        private const val SEARCH_THROTTLE_MS = 120L
        private const val PREEMPT_MS = 900L
        private const val LINK_GRACE_MS = 2500L
        private const val SETTLE_MS = 1200L
        private const val MIN_BACK_INTERVAL_MS = 700L
        private const val RETRY_BACK_MS = 1000L
        private const val MAX_BACK_STREAK = 3
        private const val MAX_NODES = 800
        private const val BUDGET_TICK_MS = 1000L
    }
}
