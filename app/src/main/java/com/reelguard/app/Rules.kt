package com.reelguard.app

/** View IDs and labels used to recognise Instagram screens. */
object Rules {

    const val INSTAGRAM = "com.instagram.android"

    // Reels tab in the bottom bar
    val REELS_TAB = listOf("clips_tab")
    val REELS_TAB_LABELS = listOf("Reels", "Reels tab")

    // Reels player container
    val REELS_VIEWER = listOf("clips_viewer", "reel_viewer", "clips_viewer_view")

    // Reels pager (for detecting swipes)
    val REELS_PAGER = listOf("reels_pager", "clips_pager", "view_pager")

    // DM thread
    val DM_THREAD = listOf("thread_view", "direct_thread", "dm_thread")

    // Bottom tab bar
    val TAB_BAR = listOf("tab_bar", "bottom_tab_bar", "tab_bar_container")

    // Search tab and field
    val SEARCH_TAB = listOf("search_tab")
    val SEARCH_TAB_LABELS = listOf("Search", "Search tab")
    val SEARCH_FIELD = listOf("search_field", "search_box", "action_bar_search")

    // Explore grid reels (player opened from the Explore tab)
    val EXPLORE_REELS = listOf(
        "peek_container",
        "explore_reel_viewer",
        "explore_clips_viewer",
        "clips_viewer_explore"
    )

    /** True if [id] matches any entry in [list] (exact or suffix match after ":id/"). */
    fun matches(id: String, list: List<String>): Boolean =
        list.any { id == it || id.endsWith("_$it") || id.contains(it) }
}
