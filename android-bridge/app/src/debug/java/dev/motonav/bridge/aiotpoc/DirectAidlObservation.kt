package dev.motonav.bridge.aiotpoc

import dev.motonav.bridge.SourceToken
import java.util.concurrent.TimeUnit

/** Fixed allowlist only. Never takes a payload, key, token, road name or exception message. */
class DirectAidlObservation(private val token: SourceToken, private val io: DirectRpcExecutor,
    private val write: (String) -> Unit) {
    private var lastCallbackNs = 0L
    private var callbackIntervalMs = -1L
    private var lastStage: AidlStage? = null
    private var unregisterCompleted = false
    private var lastType4ParseUs = -1L
    private var maxType4ParseUs = -1L
    private var firstFailure: AidlStage? = null
    private var unregister: AidlStage = AidlStage.UNREGISTER_NOT_REQUIRED

    @Synchronized fun record(stage: AidlStage, type4ParseUs: Long? = null) {
        val now = System.nanoTime()
        if (type4ParseUs != null) {
            lastType4ParseUs = type4ParseUs
            maxType4ParseUs = maxOf(maxType4ParseUs, type4ParseUs)
        }
        if (stage == AidlStage.CALLBACK_RECEIVED) {
            callbackIntervalMs = if (lastCallbackNs == 0L) -1 else TimeUnit.NANOSECONDS.toMillis(now - lastCallbackNs)
            lastCallbackNs = now
        }
        if (stage in setOf(AidlStage.QUEUE_REJECTED, AidlStage.FD_READ_FAILED, AidlStage.FD_READ_TIMEOUT,
                AidlStage.DECRYPT_FAILED, AidlStage.ENVELOPE_INVALID, AidlStage.PAYLOAD_PARSE_FAILED,
                AidlStage.CALLBACK_JOB_FAILED, AidlStage.CALLBACK_REMOTE_ERROR) && firstFailure == null) firstFailure = stage
        val queuedAfterStart = stage == AidlStage.UNREGISTER_PENDING && unregister == AidlStage.UNREGISTER_STARTED
        if (stage.name.startsWith("UNREGISTER_") && !unregisterCompleted && !queuedAfterStart) {
            unregister = stage
            unregisterCompleted = stage != AidlStage.UNREGISTER_PENDING && stage != AidlStage.UNREGISTER_STARTED
        }
        lastStage = stage
        write("DIRECT_AIDL_EVENT elapsedMs=${TimeUnit.NANOSECONDS.toMillis(now)} ${safeSummary()}")
    }

    @Synchronized fun safeSummary(): String =
        "session=${token.instanceId} generation=${token.generation} stage=$lastStage " +
            "firstFailure=$firstFailure unregister=$unregister serviceDestroyed=UNKNOWN callbackIntervalMs=$callbackIntervalMs " +
            "lastType4ParseUs=$lastType4ParseUs maxType4ParseUs=$maxType4ParseUs ${io.safeSummary()}"
}
