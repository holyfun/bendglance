package dev.motonav.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug-only declaration channel for the run mode.
 *
 * The harness declares the environment *before* capture, e.g.
 * `adb shell am broadcast -a dev.motonav.bridge.DECLARE_NAVIGATION_MODE --es mode DRIVING_SIMULATION -p dev.motonav.bridge`.
 * Mode is never derived from UI text after the fact; the tree only supplies candidate evidence
 * that the declared mode's contract accepts or rejects.
 */
class TestEnvReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION = "dev.motonav.bridge.DECLARE_NAVIGATION_MODE"
        const val EXTRA_MODE = "mode"
        private const val TAG = "MotoNavTestEnv"
    }
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val mode = NavigationMode.parse(intent.getStringExtra(EXTRA_MODE))
        if (mode == null) { Log.w(TAG, "ignored undeclared mode"); return }
        NavigationRunContext.declare(mode, context)
        Log.i(TAG, "declared=${mode.id} testEnv=${mode.testEnv ?: "NONE"}")
    }
}
