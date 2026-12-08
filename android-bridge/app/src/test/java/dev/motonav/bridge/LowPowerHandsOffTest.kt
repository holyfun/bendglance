package dev.motonav.bridge

import org.junit.Assert.*
import org.junit.Test

/**
 * Covers the low-power hands-off state machine: repeat enable/disable, fast toggling,
 * user-brightness precedence, failed attach/detach, and process-death recovery.
 *
 * The driver mimics LowPowerHandsOffController: window actions are confirmed immediately,
 * so a test can assert on the actions a single operator tap produced.
 */
class LowPowerHandsOffTest {
    private val baseline = DisplayBaseline(systemBrightness = 10, brightnessMode = 1,
        appWindowBrightness = null, appKeepScreenOn = false)

    private class Driver {
        var snapshot = HandsOffSnapshot()
            private set
        val all = mutableListOf<HandsOffAction>()

        fun send(event: HandsOffEvent): List<HandsOffAction> {
            val transition = HandsOffPolicy.decide(snapshot, event)
            snapshot = transition.snapshot
            all += transition.actions
            val confirmations = transition.actions.mapNotNull { action ->
                when (action) {
                    is HandsOffAction.AttachOverlay -> HandsOffEvent.OverlayShown
                    HandsOffAction.DetachOverlay -> HandsOffEvent.ExitFinished
                    else -> null
                }
            }
            for (confirmation in confirmations) {
                val step = HandsOffPolicy.decide(snapshot, confirmation)
                snapshot = step.snapshot
                all += step.actions
            }
            return transition.actions
        }
    }

    private fun Driver.enable(baseline: DisplayBaseline = this@LowPowerHandsOffTest.baseline) = send(HandsOffEvent.Enable(baseline))
    private fun Driver.disable() = send(HandsOffEvent.Disable)

    @Test fun enableAttachesOneWindowAndRecordsBaseline() {
        val driver = Driver()
        val actions = driver.enable()
        assertEquals(HandsOffState.ACTIVE, driver.snapshot.state)
        assertTrue(driver.snapshot.overlayAttached)
        assertTrue(driver.snapshot.keepScreenOn)
        assertTrue(driver.snapshot.brightnessRequestInWindow)
        assertTrue(driver.snapshot.restoreAvailable)
        assertEquals(baseline, driver.snapshot.baseline)
        assertEquals(HandsOffPolicy.LOW_POWER_BRIGHTNESS, driver.snapshot.brightnessRequested!!, 0.0001f)
        assertTrue(actions.contains(HandsOffAction.AttachOverlay(HandsOffPolicy.LOW_POWER_BRIGHTNESS)))
    }

    @Test fun enablingAgainWhileActiveKeepsTheOriginalBaselineAndTouchesNothing() {
        val driver = Driver()
        driver.enable()
        val second = DisplayBaseline(systemBrightness = 200, brightnessMode = 0,
            appWindowBrightness = 0.5f, appKeepScreenOn = true)
        val actions = driver.enable(second)
        assertTrue(actions.isEmpty())
        assertEquals(baseline, driver.snapshot.baseline)
        assertTrue(driver.snapshot.active)
        assertTrue(driver.snapshot.keepScreenOn)
        assertEquals("ALREADY_ACTIVE", driver.snapshot.note)
    }

    @Test fun enablingWhileEnteringDoesNotResetTheRecordedBaseline() {
        val entering = HandsOffSnapshot(state = HandsOffState.ENTERING, baseline = baseline)
        val transition = HandsOffPolicy.decide(entering, HandsOffEvent.Enable(
            DisplayBaseline(200, 0, null, true)))
        assertEquals(baseline, transition.snapshot.baseline)
        assertEquals(HandsOffState.ENTERING, transition.snapshot.state)
        assertTrue(transition.actions.isEmpty())
    }

    @Test fun disablingWhenOffHasNoActionsAndNoStateChange() {
        val driver = Driver()
        val actions = driver.disable()
        assertTrue(actions.isEmpty())
        assertEquals(HandsOffState.OFF, driver.snapshot.state)
        assertNull(driver.snapshot.baseline)
        assertTrue(driver.all.isEmpty())
    }

    @Test fun disableRemovesTheWindowAndClearsTheBaseline() {
        val driver = Driver()
        driver.enable()
        driver.disable()
        assertEquals(HandsOffState.OFF, driver.snapshot.state)
        assertNull(driver.snapshot.baseline)
        assertFalse(driver.snapshot.overlayAttached)
        assertFalse(driver.snapshot.keepScreenOn)
        assertFalse(driver.snapshot.brightnessRequestInWindow)
        assertFalse(driver.snapshot.restoreAvailable)
        assertTrue(driver.all.contains(HandsOffAction.ClearPersisted))
    }

    @Test fun disablingTwiceAfterExitDoesNothing() {
        val driver = Driver()
        driver.enable(); driver.disable()
        val before = driver.all.size
        val actions = driver.disable()
        assertTrue(actions.isEmpty())
        assertEquals(before, driver.all.size)
        assertFalse(driver.snapshot.restoreAvailable)
    }

    @Test fun fastEnableDisableEnableUsesTheSecondBaseline() {
        val driver = Driver()
        driver.enable()
        driver.disable()
        val later = DisplayBaseline(systemBrightness = 64, brightnessMode = 1,
            appWindowBrightness = null, appKeepScreenOn = false)
        driver.enable(later)
        assertEquals(HandsOffState.ACTIVE, driver.snapshot.state)
        assertEquals(later, driver.snapshot.baseline)
    }

    @Test fun userBrightnessChangeYieldsBrightnessButKeepsScreenOn() {
        val driver = Driver()
        driver.enable()
        val actions = driver.send(HandsOffEvent.SystemBrightnessChanged(180, 0))
        assertTrue(driver.snapshot.active)
        assertTrue(driver.snapshot.brightnessYielded)
        assertFalse(driver.snapshot.brightnessRequestInWindow)
        assertNull(driver.snapshot.brightnessRequested)
        assertTrue(driver.snapshot.keepScreenOn)
        assertTrue(actions.contains(HandsOffAction.SetOverlayBrightness(null)))
        assertTrue(driver.snapshot.restoreAvailable)
    }

    @Test fun echoingTheBaselineValuesDoesNotYield() {
        val driver = Driver()
        driver.enable()
        val actions = driver.send(HandsOffEvent.SystemBrightnessChanged(10, 1))
        assertTrue(actions.isEmpty())
        assertFalse(driver.snapshot.brightnessYielded)
        assertTrue(driver.snapshot.brightnessRequestInWindow)
    }

    @Test fun furtherChangesAfterYieldingAreIdempotent() {
        val driver = Driver()
        driver.enable()
        driver.send(HandsOffEvent.SystemBrightnessChanged(180, 0))
        val size = driver.all.size
        val actions = driver.send(HandsOffEvent.SystemBrightnessChanged(60, 0))
        assertTrue(actions.isEmpty())
        assertEquals(size, driver.all.size)
    }

    @Test fun brightnessReportBeforeActiveIsIgnored() {
        val off = HandsOffPolicy.decide(HandsOffSnapshot(), HandsOffEvent.SystemBrightnessChanged(1, 1))
        assertTrue(off.actions.isEmpty())
        assertEquals(HandsOffState.OFF, off.snapshot.state)
    }

    @Test fun rejectedAttachHoldsNothingAndCanBeRetried() {
        val entering = HandsOffSnapshot(state = HandsOffState.ENTERING, baseline = baseline)
        val failed = HandsOffPolicy.decide(entering, HandsOffEvent.OverlayFailed("NO_OVERLAY_PERMISSION"))
        assertEquals(HandsOffState.ERROR, failed.snapshot.state)
        assertFalse(failed.snapshot.overlayAttached)
        assertFalse(failed.snapshot.restoreAvailable)
        assertEquals("NO_OVERLAY_PERMISSION", failed.snapshot.note)
        assertTrue(failed.actions.contains(HandsOffAction.ClearPersisted))
        // Nothing is held, so a retry is allowed and re-reads the baseline.
        val retry = HandsOffPolicy.decide(failed.snapshot, HandsOffEvent.Enable(baseline))
        assertEquals(HandsOffState.ENTERING, retry.snapshot.state)
    }

    @Test fun windowLostWhileActiveIsReportedWithoutAPhantomRestore() {
        val driver = Driver()
        driver.enable()
        val actions = driver.send(HandsOffEvent.OverlayFailed("WINDOW_NOT_ATTACHED"))
        assertEquals(HandsOffState.ERROR, driver.snapshot.state)
        assertTrue(driver.snapshot.partial)
        assertFalse(driver.snapshot.overlayAttached)
        assertFalse(driver.snapshot.keepScreenOn)
        assertFalse(driver.snapshot.restoreAvailable)
        assertTrue(actions.contains(HandsOffAction.ClearPersisted))
    }

    @Test fun enteringDoesNotClaimActiveUntilTheWindowIsConfirmed() {
        val entering = HandsOffPolicy.decide(HandsOffSnapshot(), HandsOffEvent.Enable(baseline))
        assertEquals(HandsOffState.ENTERING, entering.snapshot.state)
        assertFalse(entering.snapshot.overlayAttached)
        assertFalse(entering.snapshot.keepScreenOn)
        assertFalse(entering.snapshot.brightnessRequestInWindow)
        // addView() returning is not proof; only an observed attachment may promote this.
        val active = HandsOffPolicy.decide(entering.snapshot, HandsOffEvent.OverlayShown)
        assertEquals(HandsOffState.ACTIVE, active.snapshot.state)
        assertTrue(active.snapshot.overlayAttached)
    }

    @Test fun strayConfirmationsOutsideEnteringChangeNothing() {
        val off = HandsOffPolicy.decide(HandsOffSnapshot(), HandsOffEvent.OverlayShown)
        assertEquals(HandsOffState.OFF, off.snapshot.state)
        assertTrue(off.actions.isEmpty())
        val error = HandsOffSnapshot(state = HandsOffState.ERROR, baseline = baseline,
            note = "WINDOW_NOT_ATTACHED")
        val stillError = HandsOffPolicy.decide(error, HandsOffEvent.OverlayShown)
        assertEquals(HandsOffState.ERROR, stillError.snapshot.state)
        assertTrue(stillError.actions.isEmpty())
    }

    @Test fun unconfirmedRemovalBlocksReEnableAndStaysRestorable() {
        val failed = HandsOffPolicy.decide(
            HandsOffSnapshot(state = HandsOffState.ENTERING, baseline = baseline),
            HandsOffEvent.OverlayFailed("WINDOW_NOT_ATTACHED", windowMayRemain = true))
        assertEquals(HandsOffState.ERROR, failed.snapshot.state)
        assertTrue(failed.snapshot.pendingCleanup)
        assertTrue(failed.snapshot.partial)
        assertTrue(failed.snapshot.restoreAvailable)
        // Re-enabling now would orphan the old window: it must wait for the cleanup to land.
        val blocked = HandsOffPolicy.decide(failed.snapshot, HandsOffEvent.Enable(baseline))
        assertTrue(blocked.actions.isEmpty())
        assertEquals(HandsOffState.ERROR, blocked.snapshot.state)
        // Closing retries the removal, and success clears the obligation.
        val closing = HandsOffPolicy.decide(failed.snapshot, HandsOffEvent.Disable)
        assertEquals(HandsOffState.EXITING, closing.snapshot.state)
        assertTrue(closing.actions.contains(HandsOffAction.DetachOverlay))
        val done = HandsOffPolicy.decide(closing.snapshot, HandsOffEvent.ExitFinished)
        assertEquals(HandsOffState.OFF, done.snapshot.state)
        assertFalse(done.snapshot.pendingCleanup)
        assertFalse(done.snapshot.restoreAvailable)
    }

    @Test fun brightnessChangedWhileEnteringIsReconciledAtPromotion() {
        val entering = HandsOffPolicy.decide(HandsOffSnapshot(), HandsOffEvent.Enable(baseline))
        // While ENTERING the observer cannot act yet, but the change must not be forgotten.
        val during = HandsOffPolicy.decide(entering.snapshot, HandsOffEvent.SystemBrightnessChanged(180, 0))
        assertEquals(HandsOffState.ENTERING, during.snapshot.state)
        assertTrue(during.actions.isEmpty())
        // The controller re-samples on promotion, so the same values must yield then.
        val active = HandsOffPolicy.decide(entering.snapshot, HandsOffEvent.OverlayShown)
        val reconciled = HandsOffPolicy.decide(active.snapshot,
            HandsOffEvent.SystemBrightnessChanged(180, 0))
        assertTrue(reconciled.snapshot.brightnessYielded)
        assertFalse(reconciled.snapshot.brightnessRequestInWindow)
        assertTrue(reconciled.actions.contains(HandsOffAction.SetOverlayBrightness(null)))
    }

    @Test fun rejectedBrightnessYieldKeepsTheOverrideInsteadOfClaimingSuccess() {
        val driver = Driver()
        driver.enable()
        driver.send(HandsOffEvent.SystemBrightnessChanged(180, 0))
        assertTrue(driver.snapshot.brightnessYielded)
        // The window update was rejected: the low brightness override is still in force.
        val actions = driver.send(HandsOffEvent.BrightnessYieldFailed)
        assertTrue(driver.snapshot.active)
        assertFalse(driver.snapshot.brightnessYielded)
        assertTrue(driver.snapshot.brightnessRequestInWindow)
        assertTrue(driver.snapshot.keepScreenOn)
        assertEquals(HandsOffPolicy.LOW_POWER_BRIGHTNESS, driver.snapshot.brightnessRequested!!, 0.0001f)
        assertEquals("BRIGHTNESS_YIELD_FAILED", driver.snapshot.note)
        assertTrue(driver.snapshot.restoreAvailable)
        // The corrected state is what gets persisted, not the optimistic one.
        assertTrue(actions.any { it is HandsOffAction.Persist && !it.snapshot.brightnessYielded })
        assertFalse(actions.any { it is HandsOffAction.Persist && it.snapshot.brightnessYielded })
    }

    @Test fun aFailedYieldCanBeRetriedByTheNextBrightnessChange() {
        val driver = Driver()
        driver.enable()
        driver.send(HandsOffEvent.SystemBrightnessChanged(180, 0))
        driver.send(HandsOffEvent.BrightnessYieldFailed)
        val retry = driver.send(HandsOffEvent.SystemBrightnessChanged(181, 0))
        assertTrue(driver.snapshot.brightnessYielded)
        assertFalse(driver.snapshot.brightnessRequestInWindow)
        assertTrue(retry.contains(HandsOffAction.SetOverlayBrightness(null)))
    }

    @Test fun yieldFailureOutsideAnActiveYieldIsIgnored() {
        val off = HandsOffPolicy.decide(HandsOffSnapshot(), HandsOffEvent.BrightnessYieldFailed)
        assertTrue(off.actions.isEmpty())
        assertEquals(HandsOffState.OFF, off.snapshot.state)

        val driver = Driver()
        driver.enable()
        val size = driver.all.size
        val actions = driver.send(HandsOffEvent.BrightnessYieldFailed)
        assertTrue(actions.isEmpty())
        assertEquals(size, driver.all.size)
        assertTrue(driver.snapshot.brightnessRequestInWindow)
        assertEquals("ACTIVE", driver.snapshot.note)
    }

    @Test fun detachFailureKeepsTheRestoreObligation() {
        val driver = Driver()
        driver.enable()
        val exiting = HandsOffPolicy.decide(driver.snapshot, HandsOffEvent.Disable)
        val failed = HandsOffPolicy.decide(exiting.snapshot, HandsOffEvent.ExitFailed("DETACH_FAILED:IllegalArgument"))
        assertEquals(HandsOffState.ERROR, failed.snapshot.state)
        assertTrue(failed.snapshot.partial)
        assertTrue(failed.snapshot.overlayAttached)
        assertTrue(failed.snapshot.pendingCleanup)
        assertTrue(failed.snapshot.restoreAvailable)
        // Still holding a window: enable must not silently restart the mode.
        assertTrue(HandsOffPolicy.decide(failed.snapshot, HandsOffEvent.Enable(baseline)).actions.isEmpty())
        // A second disable retries the detach.
        val retry = HandsOffPolicy.decide(failed.snapshot, HandsOffEvent.Disable)
        assertEquals(HandsOffState.EXITING, retry.snapshot.state)
        assertTrue(retry.actions.contains(HandsOffAction.DetachOverlay))
    }

    @Test fun processDeathNeverPretendsTheModeIsStillActive() {
        val recovered = HandsOffPolicy.decide(HandsOffSnapshot(), HandsOffEvent.Recovered(HandsOffState.ACTIVE))
        assertEquals(HandsOffState.OFF, recovered.snapshot.state)
        assertEquals("PREVIOUS_MODE_ENDED_WITH_PROCESS", recovered.snapshot.note)
        assertFalse(recovered.snapshot.restoreAvailable)
        assertTrue(recovered.actions.contains(HandsOffAction.ClearPersisted))
    }

    @Test fun recoveryOfACleanRecordDoesNothing() {
        val recovered = HandsOffPolicy.decide(HandsOffSnapshot(), HandsOffEvent.Recovered(HandsOffState.OFF))
        assertEquals(HandsOffState.OFF, recovered.snapshot.state)
        assertNull(recovered.snapshot.note)
        assertTrue(recovered.actions.isEmpty())
    }

    @Test fun targetBrightnessNeverRaisesWhatTheUserAlreadyChose() {
        assertEquals(HandsOffPolicy.LOW_POWER_BRIGHTNESS, HandsOffPolicy.targetBrightness(null), 0.0001f)
        // A bright manual setting is pulled down to the low-power target.
        assertEquals(0.01f, HandsOffPolicy.targetBrightness(DisplayBaseline(255, 0, null, false)), 0.0001f)
        assertEquals(0.01f, HandsOffPolicy.targetBrightness(DisplayBaseline(10, 1, null, false)), 0.0001f)
        // Already darker than the target: keep the user's value instead of raising it.
        assertEquals(2 / 255f, HandsOffPolicy.targetBrightness(DisplayBaseline(2, 1, null, false)), 0.0001f)
        assertEquals(0f, HandsOffPolicy.targetBrightness(DisplayBaseline(0, 1, null, false)), 0.0001f)
    }

    @Test fun recordSurvivesEncodeDecode() {
        val snapshot = HandsOffSnapshot(state = HandsOffState.ACTIVE, baseline = baseline,
            overlayAttached = true, keepScreenOn = true, brightnessRequested = 0.02f,
            brightnessRequestInWindow = true, brightnessYielded = true, partial = true, note = "X")
        val decoded = HandsOffRecord.decode(HandsOffRecord.encode(snapshot))!!
        assertEquals(HandsOffState.ACTIVE, decoded.state)
        assertEquals(baseline, decoded.baseline)
        assertTrue(decoded.brightnessYielded)
        assertTrue(decoded.partial)
    }

    @Test fun recordRejectsForeignOrEmptyPayloads() {
        assertNull(HandsOffRecord.decode(null))
        assertNull(HandsOffRecord.decode(""))
        assertNull(HandsOffRecord.decode("hello"))
        assertNull(HandsOffRecord.decode("v1;state=NOT_A_STATE"))
        assertNull(HandsOffRecord.decode("v2;state=ACTIVE"))
    }

    // ---- failed post-first-frame pass, failed brightness hand-back, and the copy they produce ----

    @Test fun aFailedPostFirstFramePassHoldsNothingAndCanBeRetriedImmediately() {
        val entering = HandsOffSnapshot(state = HandsOffState.ENTERING, baseline = baseline,
            note = "ENTERING")
        val failed = HandsOffPolicy.decide(entering,
            HandsOffEvent.OverlayFailed("REFRESH_FAILED"))

        assertEquals(HandsOffState.ERROR, failed.snapshot.state)
        assertFalse(failed.snapshot.overlayAttached)
        assertFalse(failed.snapshot.keepScreenOn)
        assertFalse(failed.snapshot.brightnessRequestInWindow)
        assertFalse(failed.snapshot.pendingCleanup)
        // Nothing is held, so a second tap must be able to try again with a fresh baseline.
        val retry = HandsOffPolicy.decide(failed.snapshot, HandsOffEvent.Enable(baseline))
        assertEquals(HandsOffState.ENTERING, retry.snapshot.state)
        assertTrue(retry.actions.contains(HandsOffAction.AttachOverlay(HandsOffPolicy.LOW_POWER_BRIGHTNESS)))
    }

    @Test fun aFailedPassWhoseWindowCouldNotBeRemovedStillRequiresAClose() {
        val entering = HandsOffSnapshot(state = HandsOffState.ENTERING, baseline = baseline)
        val failed = HandsOffPolicy.decide(entering,
            HandsOffEvent.OverlayFailed("REFRESH_FAILED", windowMayRemain = true))

        assertEquals(HandsOffState.ERROR, failed.snapshot.state)
        assertTrue(failed.snapshot.pendingCleanup)
        assertTrue(failed.snapshot.partial)
        // Re-entering stays blocked until the leftover window is gone...
        val enable = HandsOffPolicy.decide(failed.snapshot, HandsOffEvent.Enable(baseline))
        assertEquals(HandsOffState.ERROR, enable.snapshot.state)
        // ...and closing it is still available.
        val close = HandsOffPolicy.decide(failed.snapshot, HandsOffEvent.Disable)
        assertEquals(HandsOffState.EXITING, close.snapshot.state)
        assertTrue(close.actions.contains(HandsOffAction.DetachOverlay))
    }

    @Test fun aRejectedBrightnessHandBackIsAnnouncedInsteadOfReportedAsSuccess() {
        val driver = Driver()
        driver.enable()
        driver.send(HandsOffEvent.SystemBrightnessChanged(brightness = 60, mode = 1))
        assertTrue(driver.snapshot.brightnessYielded)

        driver.send(HandsOffEvent.BrightnessYieldFailed)
        assertFalse(driver.snapshot.brightnessYielded)
        assertEquals("BRIGHTNESS_YIELD_FAILED", driver.snapshot.note)

        val copy = HandsOffPolicy.activeDetail(driver.snapshot)
        assertTrue("expected the failed hand-back to be named: $copy", copy.contains("交回失败"))
        assertFalse("must not claim the brightness was handed back: $copy", copy.contains("已交回"))
    }

    @Test fun activeCopyOnlyDescribesTheRequestNotAMeasuredPanelValue() {
        val snapshot = HandsOffSnapshot(state = HandsOffState.ACTIVE, baseline = baseline,
            overlayAttached = true, keepScreenOn = true, brightnessRequested = 0.02f,
            brightnessRequestInWindow = true, note = "ACTIVE")
        val copy = HandsOffPolicy.activeDetail(snapshot)
        assertTrue("expected keep-awake to be named: $copy", copy.contains("保持常亮"))
        assertTrue("expected the request wording: $copy", copy.contains("请求"))
        assertFalse("must not claim the panel was dimmed: $copy", copy.contains("降到最低"))
        assertFalse("must not claim a system-wide change: $copy", copy.contains("系统设置已改"))
    }
}
