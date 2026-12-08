package dev.motonav.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** Debug-only, shell protected. Explicit adb broadcast works only during an active real capture. */
class DebugMarkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "dev.motonav.bridge.DEBUG_MARK") {
            Log.w("MotoNavCapture", "MARK ignored: unknown action"); return
        }
        // WB07D.1: an adb-driven run has no capture service to attach the
        // attempt log, so the channel is enabled here as well (idempotent).
        AssetAttemptLog.attach(context)
        // WB07D.1: the mode every attempt row must carry. Only the four values
        // the SIM-RIDE contract allows are accepted; an unrecognised label is
        // refused rather than stored, so "UNKNOWN" keeps meaning "not stamped".
        if (intent.hasExtra("navMode")) {
            val label = intent.getStringExtra("navMode").orEmpty()
            val ok = AssetAttemptLog.setNavigationMode(label)
            Log.i("MotoNavLargeCard", "NAV_MODE=$label accepted=$ok")
            return
        }
        // Transport-only fixture run: sends the five 4c assets over the real queue.
        // Needs an enabled visual session (NAV binding done), not a capture.
        // largeCardForce=true additionally skips the EV1 producer gate.
        // Marks the link as a mobile endpoint so the next connect asks for
        // CONNECTION_PRIORITY_HIGH. The request is made once per connection,
        // so this must be followed by a reconnect (stop/start Bridge).
        if (intent.getBooleanExtra("prepareLowLatency", false)) {
            MobileBitmapRuntime.transport.mobileSelected = true
            Log.i("MotoNavLargeCard", "PREPARE mobileSelected=true (reconnect to apply)")
            return
        }
        if (intent.hasExtra("forceMtu23")) {
            val on = intent.getBooleanExtra("forceMtu23", false)
            MobileBitmapRuntime.transport.forceMtu23 = on
            Log.i("MotoNavLargeCard", "FORCE_MTU23=$on (reconnect to apply)")
            return
        }
        if (intent.hasExtra("muteNav")) {
            val mute = intent.getBooleanExtra("muteNav", false)
            MobileBitmapRuntime.transport.muteNavWrites = mute
            Log.i("MotoNavLargeCard", "MUTE_NAV=$mute")
            return
        }
        // P3 trial: run the real producer on live frames. Default off; the
        // switch only relaxes the P3 path, never the transport gates.
        if (intent.hasExtra("largeCardProduce")) {
            val on = intent.getBooleanExtra("largeCardProduce", false)
            LargeCardRuntime.setEnabled(on, context)
            Log.i("MotoNavLargeCard", "PRODUCE=$on ${LargeCardRuntime.status}")
            return
        }
        // WB07D: the first end-to-end transaction. A frozen asset is rebuilt by
        // the real producer from its own source frame, then carried by the real
        // sender. Index selects which of the five reviewed assets to use.
        if (intent.hasExtra("largeCardFixture")) {
            val index = intent.getIntExtra("largeCardFixture", 0)
            val outcome = LargeCardFixtureRun.start(MobileBitmapRuntime.transport, index)
            Log.i("MotoNavLargeCard", "FIXTURE=$index $outcome")
            return
        }
        if (intent.getBooleanExtra("largeCardFixtureStop", false)) {
            LargeCardFixtureRun.stop("ADB")
            Log.i("MotoNavLargeCard", "FIXTURE_STOP ${LargeCardFixtureRun.summary()}")
            return
        }
        // Persisted auto-hold: every fresh commit keeps its card for N seconds.
        // Set once at home; the ride then needs no adb at all.
        if (intent.hasExtra("largeCardHoldAutoSec")) {
            LargeCardRuntime.setHold(intent.getIntExtra("largeCardHoldAutoSec", 0), context)
            Log.i("MotoNavLargeCard", "HOLD_AUTO ${LargeCardRuntime.status}")
            return
        }
        // Hold the resident card on the panel for a bounded number of seconds.
        // A junction card only lives a few seconds on the phone, which is shorter
        // than anyone can photograph it; KEEP re-issues the lease for the pixels
        // already in the resident slot, so the panel keeps showing the same card.
        if (intent.hasExtra("largeCardHoldSec")) {
            val sec = intent.getIntExtra("largeCardHoldSec", 0).coerceIn(0, 600)
            val until = SystemClock.elapsedRealtime() + sec * 1000L
            val main = Handler(Looper.getMainLooper())
            var held = 0
            val tick = object : Runnable {
                override fun run() {
                    if (SystemClock.elapsedRealtime() >= until) {
                        Log.i("MotoNavLargeCard", "HOLD_END ticks=$held")
                        return
                    }
                    if (MobileBitmapRuntime.transport.holdResidentCard()) held++
                    main.postDelayed(this, 500)
                }
            }
            main.post(tick)
            Log.i("MotoNavLargeCard", "HOLD_SEC=$sec")
            return
        }
        if (intent.getBooleanExtra("largeCardReport", false)) {
            Log.i("MotoNavLargeCard", "REPORT ${LargeCardRuntime.summary()}")
            return
        }
        if (intent.getBooleanExtra("largeCardStop", false)) {
            LargeGuidanceDebugRun.stop("ADB")
            Log.i("MotoNavLargeCard", "STOP ${
                LargeGuidanceDebugRun.summary()}")
            return
        }
        val force = intent.getBooleanExtra("largeCardForce", false)
        if (intent.getBooleanExtra("largeCard", false) || force) {
            val scenario = intent.getStringExtra("scenario") ?: "A"
            val fault = intent.getStringExtra("fault")
            val outcome = LargeGuidanceDebugRun.start(MobileBitmapRuntime.transport, force, scenario, fault)
            Log.i("MotoNavLargeCard", "TRIGGER=$outcome force=$force scenario=$scenario fault=$fault")
            return
        }
        if (!BridgeService.captureActive) {
            Log.w("MotoNavCapture", "MARK ignored: no active real capture"); return
        }
        context.startService(Intent(context, BridgeService::class.java).setAction(BridgeService.ACTION_MARK))
    }
}
