package com.example.floatingbutton

import android.content.Context
import android.content.Intent

/**
 * The set of delivery apps being watched. DoorDash Dasher and Uber Driver
 * are enabled by default; more apps can be added from the in-app chooser.
 * Order in the set decides launch priority.
 */
object TrackedApps {

    const val DOORDASH_PACKAGE = "com.doordash.driverapp"
    const val UBER_PACKAGE = "com.ubercab.driver"

    private val DEFAULT_PACKAGES = listOf(DOORDASH_PACKAGE, UBER_PACKAGE)

    fun get(context: Context): LinkedHashSet<String> {
        val prefs = context.getSharedPreferences(
            FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE
        )
        val stored = prefs.getStringSet(FloatingButtonApp.KEY_TRACKED_PACKAGES, null)
        val result = linkedSetOf<String>()

        if (stored == null) {
            // First run: seed defaults, migrating any legacy single package.
            prefs.getString(FloatingButtonApp.KEY_TRACKED_PACKAGE, null)?.let { result += it }
            result += DEFAULT_PACKAGES
            save(context, result)
        } else {
            result += stored
        }

        // Deterministic order: defaults first, then any custom apps alphabetically.
        val ordered = result.sortedWith(
            compareBy(
                { pkg -> DEFAULT_PACKAGES.indexOf(pkg).let { if (it < 0) DEFAULT_PACKAGES.size else it } },
                { it }
            )
        )
        return LinkedHashSet(ordered)
    }

    fun save(context: Context, packages: Set<String>) {
        context.getSharedPreferences(
            FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE
        ).edit()
            .putStringSet(FloatingButtonApp.KEY_TRACKED_PACKAGES, HashSet(packages))
            .apply()
    }

    fun add(context: Context, pkg: String) {
        save(context, get(context) + pkg)
    }

    fun remove(context: Context, pkg: String) {
        save(context, get(context) - pkg)
    }

    fun isTracked(context: Context, pkg: String): Boolean = get(context).contains(pkg)

    /** Tracked packages that are actually installed, in priority order. */
    fun installedTracked(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        return get(context)
            .mapNotNull { pkg ->
                val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                    ?: return@mapNotNull null
                pkg to pm.getApplicationLabel(info).toString()
            }
    }

    /** Launch the highest-priority installed tracked app. Returns true on success. */
    fun launchBest(context: Context): Boolean {
        val pkg = installedTracked(context).firstOrNull()?.first ?: return false
        return launch(context, pkg)
    }

    fun launch(context: Context, pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }
}
