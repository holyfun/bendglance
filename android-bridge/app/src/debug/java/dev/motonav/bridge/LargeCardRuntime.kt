package dev.motonav.bridge

import android.content.Context
import android.media.Image
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** The producer remembers a card from sender acceptance. A probe completing or a
 * transfer restarting retains that offer; withdrawal, clear and disconnect release it. */
internal fun residentReferenceInvalidatedBy(event: String): Boolean =
    event == "LARGE_OFFER_WITHDRAWN" || event == "LARGE_CLEAR_REQUESTED" || event == "DISCONNECTED"

/**
 * P3 wiring: the only place that turns a captured `Image` into a large card.
 *
 * Everything here is debug-only and off by default (`LargeCardRuntime.enabled`,
 * toggled by `DebugMarkReceiver`), because P3 is still a trial whose numbers, not
 * whose behaviour, are the deliverable.
 *
 * ## Where it hooks
 *
 * Not in `MobileBitmapRuntime.frame()`: that only sees the 64 px v1 asset, never
 * the 1037x854 plane. The producer therefore runs inside
 * `MobileVisualCaptureService`'s worker, while the image lease is still open, and
 * hands the encoded asset to the main thread for `observeLarge()` -- the sender
 * is a main-thread endpoint and says so.
 *
 * ## What it is not allowed to do
 *
 * - Read a pixel before every gate passed (`LargeCardGates`).
 * - Treat `LARGE_ACCEPTED` as "on the panel". Only the sender's
 *   `LARGE_COMMITTED` line completes an offer, and only then is
 *   `changeToDisplayMs` computed.
 * - Change any 07B behaviour: no protocol, queue, MTU or state-machine edit. The
 *   only 07B-side change is two extra fields (`hash`) on existing log lines so a
 *   commit can be matched to the offer that caused it.
 */
object LargeCardRuntime {
    const val SCHEMA = "motonav-wb-07c-producer-v1"
    const val TAG = "MotoNavLargeCard"
    const val DIR_NAME = "large-card-p3"
    private const val PREFS = "large-card-p3"
    /** 40 plateaus is far more than a 10-minute ride produces; the cap is a bound, not a target. */
    const val MAX_PLATEAU_FILES = 40
    const val MAX_PLATEAU_BYTES = 6_000_000L

    @Volatile var enabled = false; private set
    @Volatile var status = "P3 大卡 producer 关闭"; private set

    // Debug: how long to keep a freshly committed card on the panel. A junction
    // card lives a few seconds on the phone; KEEP holds the same pixels so the
    // panel can be photographed, or inspected at the next stop on a ride.
    @Volatile private var holdAfterCommitMs = 0L
    @Volatile private var token: VisualCaptureToken? = null
    @Volatile private var pipeline: LargeCardPipeline? = null
    private val aidlCardHistory = AidlVisualCardHistory()
    private var directory: File? = null
    private var scratch: ByteArray? = null
    private var plateauSeq = 0
    private var plateauFiles = 0
    private var plateauBytes = 0L
    private var failures = 0L
    private var lastSkip: String? = null
    private val residentLease = LargeCardResidentLease { visualSession, residentId ->
        MobileBitmapRuntime.transport.holdResidentCard(
            expectedVisualSession = visualSession,
            expectedResidentId = residentId
        )
    }

    @Synchronized fun begin(context: Context, capture: VisualCaptureToken) {
        // The persisted switch is the only way to run a ride without adb; a
        // value set during this process still wins over a stale preference.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).let { prefs ->
            if (!enabled) enabled = prefs.getBoolean("produce", false)
            if (holdAfterCommitMs <= 0L) holdAfterCommitMs = prefs.getInt("holdSec", 0) * 1000L
        }
        token = capture
        directory = File(context.filesDir, "$DIR_NAME/${safe(capture.sessionEpoch)}-${capture.generation}")
        scratch = null
        plateauSeq = 0; plateauFiles = 0; plateauBytes = 0L; failures = 0; lastSkip = null
        residentLease.reset()
        pipeline = LargeCardPipeline(
            send = { asset -> MobileBitmapRuntime.transport.observeLarge(asset, SystemClock.elapsedRealtime()) },
            emit = { row ->
                log(row)
                if (row.optString("event") == "LARGE_FRAME" &&
                    row.optJSONObject("gate")?.optString("eligibility") == "ELIGIBLE") {
                    residentLease.onEligibleFrame()
                }
            },
            onPlateau = { plateau -> dumpPlateau(capture, plateau) },
            // The panel layout gate is authoritative for "a large card exists".
            // A second full-resolution pass costs almost the entire visible
            // lifetime of a short simulated-navigation card, so product mode
            // starts transport on the first gated frame.
            stability = LargeCardStability(confirmFrames = 1)
        )
        status = if (enabled) "P3 大卡 producer 已接入，等待 eligible 帧" else "P3 大卡 producer 关闭"
    }

    @Synchronized fun stop(capture: VisualCaptureToken, reason: String) {
        if (capture != token) return
        residentLease.reset()
        val p = pipeline
        if (p != null) {
            log(JSONObject().put("event", "LARGE_SESSION_END").put("reason", reason)
                .put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
                .put("counters", summary()))
        }
        token = null
        if (MobileEv1Evidence.shared.owner()?.source == "amap_link")
            aidlCardHistory.boundary()
        pipeline = null
        directory = null
        scratch = null
        status = "P3 大卡 producer 停止：$reason"
    }

    @Synchronized fun setHold(sec: Int, context: Context? = null) {
        holdAfterCommitMs = sec.coerceIn(0, 600) * 1000L
        if (context != null) context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt("holdSec", sec.coerceIn(0, 600)).apply()
        status = "P3 大卡持卡 ${holdAfterCommitMs / 1000}s"
        log(JSONObject().put("event", "LARGE_HOLD_SET").put("holdSec", sec)
            .put("elapsedRealtimeMs", SystemClock.elapsedRealtime()))
    }

    @Synchronized fun setEnabled(on: Boolean, context: Context? = null) {
        if (!on) residentLease.reset()
        enabled = on
        status = if (on) "P3 大卡 producer 开启" else "P3 大卡 producer 关闭"
        // Persisted so a ride does not need adb: the switch is set once at home.
        if (context != null) context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("produce", on).apply()
        log(JSONObject().put("event", "LARGE_SWITCH").put("enabled", on)
            .put("persisted", context != null)
            .put("elapsedRealtimeMs", SystemClock.elapsedRealtime()))
    }

    fun summary(): JSONObject {
        val p = pipeline
        val row = p?.summary() ?: JSONObject()
        return row.put("enabled", enabled).put("status", status)
            .put("plateauFiles", plateauFiles).put("plateauBytes", plateauBytes)
            .put("producerFailures", failures)
    }

    /** Called on main before the old sender slot is cleared. */
    fun aidlBoundary(reason: String, atMs: Long) {
        residentLease.reset()
        aidlCardHistory.boundary()
        pipeline?.invalidateResident(reason, atMs)
    }

    /**
     * Worker-thread entry point. Returns true when a frame was actually prepared
     * and queued to main, so the caller can tell "produced" from "refused".
     *
     * [main] must be the main looper: `decide` runs there because `observeLarge`
     * is a main-thread endpoint. Nothing in [LargeCardPipeline.Frame] refers to
     * the `Image`, so the lease can close as soon as this returns.
     */
    fun onFrame(capture: VisualCaptureToken, context: VisualContext, frame: VisualFrameInfo,
                image: Image, nowMs: Long, main: Handler, authority: AidlVisualFusionRuntime.Snapshot?,
                isCurrentViewport: () -> Boolean): Boolean {
        if (!enabled) return false
        val p = pipeline ?: return false
        if (capture != token) return false
        if (image.width != frame.width || image.height != frame.height) return false
        if(context.owner?.source == "amap_link" &&
            !AidlVisualFusionRuntime.frameAllowed(authority,context.owner,frame.producerElapsedMs)) return false
        val gate = try {
            gate(capture, context, frame, nowMs)
        } catch (e: Exception) {
            fail("gate", e)
            return false
        }
        if (gate.withdrawResident) {
            main.post {
                if (!enabled || capture != token || !isCurrentViewport()) return@post
                MobileBitmapRuntime.transport.observeLarge(null, SystemClock.elapsedRealtime())
            }
        }
        val prepared = try {
            p.prepare(VisualRect(0, 0, image.width, image.height), nowMs, gate) { rect -> readCore(image, rect) }
        } catch (e: Throwable) {
            fail("prepare", e)
            return false
        } ?: return false
        main.post {
            // The session may have ended between prepare and this task; dropping
            // the frame is correct, and the decoded card is simply discarded.
            if (!enabled || capture != token || !isCurrentViewport() ||
                (context.owner?.source == "amap_link" &&
                    !AidlVisualFusionRuntime.frameAllowed(authority,context.owner,frame.producerElapsedMs))) return@post
            try {
                if (context.owner?.source == "amap_link" && !aidlCardHistory.allows(prepared.signature)) {
                    p.forgetPending()
                    return@post
                }
                val outcome = p.decide(prepared)
                if (context.owner?.source == "amap_link" && outcome == LargeCardPipeline.Outcome.ACCEPTED)
                    aidlCardHistory.acceptedNewCard(prepared.signature)
            } catch (e: Throwable) {
                fail("decide", e)
            }
        }
        return true
    }

    /**
     * Sender log hook (main thread). Only `LARGE_COMMITTED` completes an offer;
     * nothing else in this stream may be read as "on the panel".
     *
     * Two events are the exception, and they say the opposite: the resident is
     * gone. They drop the producer's dedup reference, because that reference is
     * only true while the panel still holds the card it describes.
     */
    fun onSenderEvent(row: JSONObject) {
        residentLease.onSenderEvent(row)
        val event = row.optString("event")
        if (residentReferenceInvalidatedBy(event)) {
            val at = row.optLong("elapsedRealtimeMs", -1L).takeIf { it > 0 }
                ?: SystemClock.elapsedRealtime()
            pipeline?.invalidateResident("$event:${row.optString("reason")}", at)
        }
        if (!enabled) return
        if (event != "LARGE_COMMITTED") return
        val p = pipeline ?: return
        val hash = row.optString("hash", "")
        if (hash.isEmpty()) return
        val at = row.optLong("elapsedRealtimeMs", -1L).takeIf { it > 0 } ?: SystemClock.elapsedRealtime()
        // The sender stamps the first card frame that reached the wire, so the
        // two transport segments stay separable instead of being inferred from
        // a rounded duration.
        val started = row.optLong("writeStartElapsedRealtimeMs", -1L)
        val matched = p.onCommitted(hash, at, started)
        // A panel that clears a few seconds after commit is either an armed hold
        // that never fired or a hold that fired and was refused. Both used to be
        // silent, so the only way to tell them apart was to guess.
        if (matched == null) log(JSONObject().put("event", "LARGE_HOLD_SKIP")
            .put("reason", "COMMIT_UNMATCHED").put("elapsedRealtimeMs", at))
        else if (holdAfterCommitMs <= 0L) log(JSONObject().put("event", "LARGE_HOLD_SKIP")
            .put("reason", "HOLD_DISABLED").put("elapsedRealtimeMs", at))
        if (matched != null && holdAfterCommitMs > 0L) {
            val until = SystemClock.elapsedRealtime() + holdAfterCommitMs
            val expectedVisualSession = row.optLong("visualSession", -1L)
            val expectedResidentId = row.optInt("cardResidentId", 0)
            var ticks = 0
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val tick = object : Runnable {
                override fun run() {
                    if (!enabled || SystemClock.elapsedRealtime() >= until) return
                    val held = runCatching {
                        MobileBitmapRuntime.transport.holdResidentCard(
                            expectedVisualSession = expectedVisualSession,
                            expectedResidentId = expectedResidentId
                        )
                    }
                        .getOrDefault(false)
                    if (ticks++ == 0) log(JSONObject().put("event", "LARGE_HOLD_TICK")
                        .put("accepted", held).put("holdMs", holdAfterCommitMs)
                        .put("elapsedRealtimeMs", SystemClock.elapsedRealtime()))
                    main.postDelayed(this, 500)
                }
            }
            main.post(tick)
            matched.put("holdMs", holdAfterCommitMs)
        }
        if (matched == null) {
            log(JSONObject().put("event", "LARGE_COMMIT_UNMATCHED").put("hash", hash)
                .put("elapsedRealtimeMs", at).put("unmatchedCommits", p.unmatchedCommits))
            return
        }
        matched.put("assetId", row.optInt("assetId"))
            .put("transferId", row.optInt("transferId"))
            .put("cardResidentId", row.optInt("cardResidentId"))
            .put("payloadBytes", row.optInt("bytes"))
            .put("mtu", row.optInt("mtu"))
            .put("defineToCommitMs", row.optLong("defineToCommitMs", -1L))
            .put("transferMs", row.optLong("transferMs", -1L))
        log(matched)
    }

    private fun gate(capture: VisualCaptureToken, context: VisualContext, frame: VisualFrameInfo, nowMs: Long): LargeCardGate {
        val transport = MobileBitmapRuntime.transport
        return LargeCardGates.evaluate(LargeCardGateInput(
            sessionCurrent = MobileVisualRuntime.fence.current == capture &&
                MobileBitmapRuntime.largeCardSession(capture, context.owner),
            layout = LargeCardLayoutEvidence.snapshot(context.owner, nowMs),
            eligibility = MobileVisualEligibility.evaluate(context, frame, nowMs, context.owner,
                MobileVisualRuntime.fence.current),
            mtu = transport.mtu,
            capability = transport.v2Capability,
            transportConnected = transport.connected,
            transportEnabled = transport.enabled,
            navigationCurrent = context.owner?.source != "amap_link" ||
                AidlVisualFusionRuntime.snapshot(context.owner)?.navigationActive == true
        ))
    }

    private fun readCore(image: Image, rect: VisualRect): IntArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val need = rect.width * plane.pixelStride
        val buffer = scratch?.takeIf { it.size >= need } ?: ByteArray(need).also { scratch = it }
        return VisualPixelReader.readRoi(image.width, image.height, plane.pixelStride, plane.rowStride,
            plane.buffer, rect, buffer).rgb
    }

    /**
     * Bounded, like the arrival evidence: 40 files / 6 MB per capture session,
     * written as PNG plus a sidecar so a `(0.05, 0.15]` plateau can be reviewed
     * by eye together with the distance that produced it.
     */
    private fun dumpPlateau(capture: VisualCaptureToken, plateau: LargeCardPipeline.Plateau) {
        val dir = directory ?: return
        if (plateauFiles >= MAX_PLATEAU_FILES) return
        try {
            val png = VisualAmbiguousCapture.pngBytes(plateau.rgb,
                LargeCardResampler.OUT_WIDTH, LargeCardResampler.OUT_HEIGHT)
            if (plateauBytes + png.size > MAX_PLATEAU_BYTES) return
            if (!dir.isDirectory && !dir.mkdirs()) return
            val base = "plateau-%03d-d%04d".format(++plateauSeq, Math.round(plateau.distance * 1000).toInt())
            writeStable(File(dir, "$base.png"), png)
            writeStable(File(dir, "$base.json"), JSONObject()
                .put("schema", SCHEMA).put("kind", "large_card_plateau")
                .put("sessionEpoch", capture.sessionEpoch).put("captureGeneration", capture.generation)
                .put("distanceToSent", plateau.distance).put("stableCount", plateau.stableCount)
                .put("elapsedRealtimeMs", plateau.atMs)
                .put("gate", JSONObject().put("stable", StructureSignature.STABLE_DISTANCE)
                    .put("change", StructureSignature.CHANGE_DISTANCE).put("provisional", true))
                .put("image", "$base.png")
                .toString(2).toByteArray(Charsets.UTF_8))
            plateauFiles++
            plateauBytes += png.size
        } catch (e: Throwable) {
            fail("plateau", e)
        }
    }

    private fun writeStable(file: File, bytes: ByteArray) {
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { out -> out.write(bytes); out.fd.sync() }
        if (!temp.renameTo(file)) {
            temp.delete()
            error("cannot write ${file.name}")
        }
    }

    private fun log(row: JSONObject) {
        row.put("schema", SCHEMA).put("kind", "large_card")
        token?.let { row.put("sessionEpoch", it.sessionEpoch).put("captureGeneration", it.generation) }
        row.put("wallTimeMs", System.currentTimeMillis())
        runCatching { MobileVisualRuntime.log?.record(row) }
        Log.d(TAG, row.toString())
    }

    private fun fail(stage: String, e: Throwable) {
        failures++
        status = "大卡 producer $stage 异常：${e.javaClass.simpleName}"
        Log.w(TAG, "producer $stage failed", e)
    }

    private fun safe(raw: String) = raw.map { if (it.isLetterOrDigit() || it in "._-") it else '_' }.joinToString("")
}
