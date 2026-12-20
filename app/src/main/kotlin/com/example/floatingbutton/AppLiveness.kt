package com.example.floatingbutton

import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks which watched apps are alive, using their notifications as the
 * signal: delivery apps post ongoing notifications (online/available/driving)
 * while running. The listener service counts them here; the floating service
 * relaunches any watched app whose notifications all disappeared after it
 * had been active — i.e. it was killed, force-stopped or swiped away.
 */
object AppLiveness {

    private val activeCounts = ConcurrentHashMap<String, Int>()
    private val everActive = ConcurrentHashMap.newKeySet<String>()

    private val everSeen = ConcurrentHashMap.newKeySet<String>()

    fun onPosted(pkg: String) {
        activeCounts[pkg] = (activeCounts[pkg] ?: 0) + 1
        everActive += pkg
    }

    fun onRemoved(pkg: String) {
        val next = (activeCounts[pkg] ?: 1) - 1
        if (next > 0) activeCounts[pkg] = next else activeCounts.remove(pkg)
    }

    fun activeCount(pkg: String): Int = activeCounts[pkg] ?: 0

    /** True once this package was seen posting notifications this session. */
    fun wasEverActive(pkg: String): Boolean = everActive.contains(pkg)

    /**
     * Mark a package as "ours to manage": seen in the foreground or launched
     * by us this session. Keep-alive only restarts managed apps, so apps the
     * user never opened are left alone.
     */
    fun onForeground(pkg: String) {
        everSeen += pkg
    }

    /** Mark a package as launched by us so keep-alive owns it from now on. */
    fun onLaunched(pkg: String) {
        everSeen += pkg
    }

    fun everSeen(pkg: String): Boolean = everSeen.contains(pkg)
}
