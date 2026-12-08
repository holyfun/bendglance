package dev.motonav.bridge

import android.content.Context

/**
 * Declared navigation mode. It is an input of the run, never inferred from what the UI happens
 * to show, so a finished run cannot be relabelled by looking at its own evidence.
 *
 * `DRIVING_SIMULATION` is a test environment, not a product mode: every result produced under it
 * carries `TEST_ENV=DRIVING_SIMULATION` and can never be reported as a motorcycle device PASS.
 */
enum class NavigationMode(val id: String, val testEnv: String?) {
    MOTORCYCLE_REAL("MOTORCYCLE_REAL", null),
    DRIVING_REAL("DRIVING_REAL", null),
    DRIVING_SIMULATION("DRIVING_SIMULATION", "DRIVING_SIMULATION"),
    UNKNOWN("UNKNOWN", null);

    val isTestEnvironment get() = testEnv != null
    companion object {
        fun parse(raw: String?): NavigationMode? = raw?.let { value -> entries.firstOrNull { it.id == value } }
    }
}

/** Current declared mode. Defaults to the only production contract that exists today. */
object NavigationRunContext {
    const val PREFS = "motonav-navigation-mode"
    private const val KEY = "declared"
    @Volatile private var declared = NavigationMode.MOTORCYCLE_REAL

    fun declared(): NavigationMode = declared
    fun testEnv(): String? = declared.testEnv

    fun declare(mode: NavigationMode, context: Context? = null) {
        declared = mode
        context?.let { it.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, mode.id).apply() }
    }

    /** Restores a previously declared run mode. Absent or invalid values fall back to motorcycle. */
    fun restore(context: Context) {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        declared = NavigationMode.parse(stored) ?: NavigationMode.MOTORCYCLE_REAL
    }
}
