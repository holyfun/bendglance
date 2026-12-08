package dev.motonav.bridge

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/**
 * WB07D.1 — one terminal record per large visual asset transmission attempt.
 *
 * ## Why this file exists
 *
 * The MTU23 re-test could not be read, because the only place an asset
 * transaction's outcome was visible was the MotoNav UI: reading it meant
 * foregrounding MotoNav, which took 高德 out of the foreground, which
 * invalidated guidance, which terminated the very transaction under test
 * (`ELIGIBILITY_FAILED`). The measurement destroyed what it measured.
 *
 * This channel is written by the sender itself, in the background, with no UI
 * and no adb logcat: `files/mobile-m2c/asset-attempts.jsonl`.
 *
 * ## What it is not
 *
 * - Not a periodic snapshot and not a UI mirror: only the instant a transaction
 *   reaches a terminal state produces a line.
 * - Not a second state machine: the outcome is derived from the existing
 *   `VisualAssetSender` terminal paths (see [outcomeFor]). If the two disagreed,
 *   the sender would be right.
 * - Not a transport input: nothing here is read back by the sender. A dropped
 *   or failed write changes diagnostics counters and nothing else.
 *
 * ## Exactly once
 *
 * [AssetAttempt] is a write-once record. The sender also drops its reference as
 * soon as it terminalizes, so a late ACK, a duplicate callback, a disconnect
 * after a timeout or a preemption followed by a late write completion all find
 * nothing to close.
 *
 * Debug source set only: the release build cannot link this and persists
 * nothing new.
 */
enum class AssetAttemptOutcome(
    /**
     * How an analyzer must count this row. `ELIGIBILITY_FAILED` is a *local*
     * termination: guidance/source went invalid, no byte was refused by the
     * link. It is never transport evidence.
     */
    val failureClass: String
) {
    /** Terminal ACK with status 1 on a complete, legal transaction. */
    COMMITTED("NONE"),

    /** The receiver answered the terminal ACK with a non-success status. */
    ACK_REJECTED("REMOTE_REJECT"),

    /** The queue drained with no terminal ACK inside the frozen window. */
    TIMEOUT("TRANSPORT"),

    /** The link went down while a transaction was in flight. */
    DISCONNECTED("LINK_DOWN"),

    /** A maneuver or a newer asset took the single in-flight stage. */
    PREEMPTED("LOCAL_PREEMPTION"),

    /** Local eligibility termination: guidance/source invalid. Never transport. */
    ELIGIBILITY_FAILED("LOCAL_ELIGIBILITY_TERMINATION"),

    /** The sender withdrew the attempt for a local reason (binding, capture, cap). */
    LOCAL_CANCELLED("LOCAL_CANCELLATION"),

    /** A write callback failed or the wire was malformed. */
    PROTOCOL_ERROR("PROTOCOL"),

    /**
     * The sender refused to emit v2 wire at all (`mtu < 247`, frozen contract).
     * Recorded so "no card" can be told apart from "card refused": without this
     * row an MTU23 session looks identical to a session that produced no card.
     * Not a transaction, so ids/bytes/fragments are null/0.
     */
    REFUSED("LOCAL_PRECONDITION");

    companion object {
        /** Stable string form for the JSONL; never the enum ordinal. */
        fun parse(name: String): AssetAttemptOutcome? = entries.firstOrNull { it.name == name }
    }
}

/**
 * One in-flight asset transaction, closed at most once.
 *
 * Counters are the sender's own view of "what actually left the queue": the
 * fragment is counted when [onFrame] sees the frame handed to the transport, not
 * when its write callback returns, so a link that dies mid-transaction still
 * reports how far it got. A later callback cannot move a closed record.
 */
internal class AssetAttempt private constructor(
    private val epoch: Long,
    private val session: Long,
    private val assetId: Int?,
    private val transferId: Int?,
    private val assetHash: String?,
    private val assetType: String,
    private val mtu: Int,
    private val startedAtElapsedMs: Long
) {
    private val lock = Any()
    private var closed = false
    private var bytes = 0L
    private var fragments = 0
    private var defineSent = false
    private var endSent = false
    private var endAtElapsedMs: Long? = null

    /** A card frame left the sender's queue for the transport. */
    fun onFrame(opcode: Int, size: Int, atElapsedMs: Long) {
        synchronized(lock) {
            if (closed) return
            fragments++
            bytes += size
            if (opcode == VisualAssetWire.DEFINE_V2) defineSent = true
            if (opcode == VisualAssetWire.END) { endSent = true; endAtElapsedMs = atElapsedMs }
        }
    }

    /** First caller wins; every later terminal callback gets null and writes nothing. */
    fun terminalize(
        outcome: AssetAttemptOutcome,
        reason: String,
        atElapsedMs: Long,
        ackStatus: Int?,
        ackObserved: Boolean,
        terminalEpoch: Long,
        eligibilityReason: String?,
        preemptionReason: String?
    ): JSONObject? = synchronized(lock) {
        if (closed) return null
        closed = true
        val end = endAtElapsedMs
        assetAttemptRow(
            epoch = terminalEpoch,
            session = session,
            assetId = assetId,
            transferId = transferId,
            assetHash = assetHash,
            assetType = assetType,
            mtu = mtu,
            bytes = bytes,
            fragments = fragments,
            startedAtElapsedMs = startedAtElapsedMs,
            endedAtElapsedMs = atElapsedMs,
            outcome = outcome,
            reason = reason,
            defineSent = defineSent,
            endSent = endSent,
            ackObserved = ackObserved,
            ackStatus = ackStatus,
            ackAgeMs = if (ackObserved && end != null && atElapsedMs >= end) atElapsedMs - end else null,
            eligibilityReason = eligibilityReason,
            preemptionReason = preemptionReason
        )
    }

    /** Read-only view for the sender's own logcat line; never used for decisions. */
    fun snapshot(): JSONObject = synchronized(lock) {
        JSONObject().put("assetId", assetId ?: JSONObject.NULL).put("transferId", transferId ?: JSONObject.NULL)
            .put("fragments", fragments).put("bytes", bytes).put("closed", closed)
    }

    companion object {
        const val TYPE_LARGE = "LARGE_GUIDANCE"
        const val TYPE_PROBE = "CAPABILITY_PROBE"

        fun transaction(epoch: Long, session: Long, assetId: Int, transferId: Int, assetHash: String?,
                        assetType: String, mtu: Int, startedAtElapsedMs: Long) =
            AssetAttempt(epoch, session, assetId, transferId, assetHash, assetType, mtu, startedAtElapsedMs)

        /**
         * A refusal is not a transaction: there is no asset id, no byte and no
         * duration. The row still has every key so an external tool never has to
         * special-case the shape.
         */
        fun refused(epoch: Long, session: Long, mtu: Int, reason: String, atElapsedMs: Long) =
            assetAttemptRow(
                epoch = epoch, session = session, assetId = null, transferId = null,
                assetHash = null, assetType = "REFUSED", mtu = mtu,
                bytes = 0L, fragments = 0, startedAtElapsedMs = atElapsedMs, endedAtElapsedMs = atElapsedMs,
                outcome = AssetAttemptOutcome.REFUSED, reason = reason,
                defineSent = false, endSent = false, ackObserved = false, ackStatus = null, ackAgeMs = null,
                eligibilityReason = null, preemptionReason = null
            )
    }
}

/**
 * Single row builder, so every terminal path emits the same key set: a missing
 * value is an explicit null, never an invented default.
 */
private fun assetAttemptRow(
    epoch: Long, session: Long, assetId: Int?, transferId: Int?, assetHash: String?, assetType: String,
    mtu: Int, bytes: Long, fragments: Int, startedAtElapsedMs: Long, endedAtElapsedMs: Long,
    outcome: AssetAttemptOutcome, reason: String, defineSent: Boolean, endSent: Boolean,
    ackObserved: Boolean, ackStatus: Int?, ackAgeMs: Long?, eligibilityReason: String?, preemptionReason: String?
): JSONObject {
    val endedWall = System.currentTimeMillis()
    val duration = (endedAtElapsedMs - startedAtElapsedMs).coerceAtLeast(0L)
    return JSONObject()
        .put("schema", AssetAttemptLog.SCHEMA)
        .put("kind", "asset_attempt")
        .put("timestamp", isoUtc(endedWall))
        .put("wallTimeMs", endedWall)
        .put("buildId", AssetAttemptLog.buildId)
        .put("assetId", assetId ?: JSONObject.NULL)
        .put("transferId", transferId ?: JSONObject.NULL)
        .put("assetHash", assetHash ?: JSONObject.NULL)
        .put("assetType", assetType)
        .put("connectionEpoch", epoch)
        .put("sessionId", session)
        .put("mtu", mtu)
        .put("bytesAttempted", bytes)
        .put("fragmentsAttempted", fragments)
        // Wall-clock and monotonic are both kept: the pair is what survives an
        // adb pull, the elapsed pair is the only thing duration may be built on.
        .put("startedAt", endedWall - duration)
        .put("endedAt", endedWall)
        .put("startedAtElapsedMs", startedAtElapsedMs)
        .put("endedAtElapsedMs", endedAtElapsedMs)
        .put("durationMs", duration)
        .put("outcome", outcome.name)
        .put("failureClass", outcome.failureClass)
        .put("reason", reason)
        .put("defineSent", defineSent)
        .put("endSent", endSent)
        .put("terminalAckObserved", ackObserved)
        .put("terminalAckStatus", ackStatus ?: JSONObject.NULL)
        .put("ackAgeMs", ackAgeMs ?: JSONObject.NULL)
        .put("eligibilityReason", eligibilityReason ?: JSONObject.NULL)
        .put("preemptionReason", preemptionReason ?: JSONObject.NULL)
        .put("navigationMode", AssetAttemptLog.navigationMode)
}

private fun isoUtc(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

/**
 * Observer-only JSONL writer.
 *
 * Disabled until [attach]; when disabled every call is a no-op, so a release
 * build (or a test that never attaches) behaves exactly like before this file
 * existed. Enabled, a record costs one line on a bounded background queue — no
 * disk IO in a GATT callback, in the chunk scheduler or under the sender's lock.
 */
object AssetAttemptLog {
    const val SCHEMA = "motonav-wb-07d-asset-attempt-v1"
    const val DIR_NAME = "mobile-m2c"
    const val FILE_NAME = "asset-attempts.jsonl"

    /** Values the SIM-RIDE contract allows; anything else is not evidence. */
    val NAVIGATION_MODES = setOf("MOTORCYCLE_REAL", "DRIVING_REAL", "DRIVING_SIMULATION", "NON_NAV")

    private const val MAX_BYTES = 8L * 1024 * 1024

    @Volatile var directory: File? = null; private set
    @Volatile var buildId: String = "UNKNOWN"
    @Volatile var navigationMode: String = "UNKNOWN"; private set

    private val written = AtomicLong(); private val budgetDropped = AtomicLong()
    private val writer by lazy { BackgroundWriter(256, "asset-attempts") }
    val health = WriteHealth()

    /**
     * Enables the channel for this process. Idempotent; the first caller wins so
     * a reconnect inside one process never repoints the file.
     */
    @Synchronized fun attach(filesDir: File) {
        if (directory != null) return
        val dir = File(filesDir, DIR_NAME)
        runCatching { dir.mkdirs() }
        buildId = runCatching { BuildConfig.EV1_BUILD_ID }.getOrDefault("UNKNOWN")
        directory = dir
    }

    fun attach(context: Context) = attach(context.filesDir)

    /**
     * Stamps the navigation mode for every row written from now on. Only the four
     * contract values are accepted: a free-form label would silently become
     * evidence, and `UNKNOWN` is what "not stamped" must look like.
     */
    fun setNavigationMode(label: String): Boolean {
        if (label !in NAVIGATION_MODES) return false
        navigationMode = label
        return true
    }

    /** Never throws, never blocks: a full queue loses the line, not the transaction. */
    fun submit(row: JSONObject): Boolean {
        val dir = directory ?: return false
        val line = (row.toString() + "\n").toByteArray(Charsets.UTF_8)
        return try {
            writer.submit(health) {
                if (closedOverBudget(dir, line.size)) { budgetDropped.incrementAndGet(); return@submit }
                runCatching { dir.mkdirs() }
                File(dir, FILE_NAME).appendBytes(line)
                written.incrementAndGet()
            }
        } catch (e: Exception) {
            health.fail(e); false
        }
    }

    private fun closedOverBudget(dir: File, add: Int): Boolean = File(dir, FILE_NAME).length() + add > MAX_BYTES

    fun counters(): JSONObject = JSONObject().put("recordsWritten", written.get())
        .put("budgetDropped", budgetDropped.get()).put("queueDropped", health.dropped)
        .put("writeFailures", health.failures).put("lastError", health.lastError ?: JSONObject.NULL)
        .put("attached", directory != null).put("navigationMode", navigationMode).put("buildId", buildId)

    /** Test seam: points the channel at a temp directory and resets the counters. */
    internal fun resetForTest(dir: File?, build: String = "TEST", mode: String = "UNKNOWN") {
        directory = dir
        buildId = build
        navigationMode = mode
        written.set(0); budgetDropped.set(0)
    }
}
