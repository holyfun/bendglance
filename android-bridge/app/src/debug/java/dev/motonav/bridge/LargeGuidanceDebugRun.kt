package dev.motonav.bridge

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * Debug-only driver: sends the five validated 4-color assets in order.
 *
 * Scope is deliberately narrow. It proves the transport (DEFINE_V2 → chunks →
 * END → ASSET_COMMITTED) on the real BLE queue, with the real MTU, while the
 * product keeps running NAV and maneuvers on the same queue. It does not
 * produce cards: no capture, no crop, no quantization, no PackBits encoding,
 * no layout switching. If a transfer fails here, the fault is in BLE, the
 * scheduler, or the receiver — not in a producer.
 *
 * Scenarios (the four rows the device test needs):
 *   A  plain bulk, no product traffic interleaved.
 *   B  bulk while M1 publishes NAV at its own cadence.
 *   C  a committed maneuver renews its lease (KEEP) while card chunks flow.
 *   D  a new maneuver arrives mid-bulk: card aborts at the next chunk
 *      boundary, maneuver commits first, card restarts from chunk 0 with
 *      fresh ids.
 *
 * Trigger: adb broadcast (see DebugMarkReceiver).
 */
object LargeGuidanceDebugRun {
    private const val TAG = "MotoNavLargeCard"
    private const val HOLD_MS = 2000L
    /** C renews faster than a card takes to transfer, so a KEEP must land
     *  between chunk writes; the other scenarios keep the product's 1 Hz. */
    private var producerMs = 1000L

    private val handler = Handler(Looper.getMainLooper())
    @Volatile var running = false; private set
    @Volatile var index = 0; private set
    @Volatile var scenario = "A"; private set
    private var sender: VisualAssetSender? = null
    private val results = mutableListOf<JSONObject>()
    private var maneuverInjected = false
    private var injectedAt = 0L
    private var writeStarts = 0
    private var keepCount = 0
    private var preempted = false
    private var restartId = 0

    /** A stable 100x100 2bpp maneuver. Content is irrelevant to transport. */
    private var maneuverSeed = 1
    private val maneuver: VisualBitmapAsset
        get() {
            val n = 100
            val bytes = ByteArray(n * n / 4) { i -> ((i * 37 + maneuverSeed * 53) and 0xff).toByte() }
            return VisualBitmapAsset(n, bytes)
        }

    fun start(s: VisualAssetSender, force: Boolean = false, mode: String = "A", fault: String? = null): String {
        if (running) return "ALREADY_RUNNING"
        if (!s.connected) return "NOT_CONNECTED"
        // The gate is per-run, not per-enable: a second run reuses the session.
        MobileBitmapRuntime.largeCardTransportOnly = force
        if (fault != null) {
            s.faultInject = fault
            Log.i(TAG, "FAULT=$fault")
        }
        if (!s.enabled) {
            // force=true skips only the EV1 producer gate. The BLE queue, MTU and
            // write mode are the product ones; the card bytes are fixtures.
            if (!force) return "NOT_ENABLED(需要先有NAV绑定)"
            MobileBitmapRuntime.largeCardTransportOnly = true
            s.enable()
            Log.i(TAG, "FORCED_ENABLE (EV1 gate bypassed for transport test)")
            handler.removeCallbacksAndMessages(null)
            handler.postDelayed({ fire(s) }, 1500)
            scenario = mode
            return "STARTED_FORCED"
        }
        scenario = mode
        fire(s)
        return "STARTED"
    }

    private fun fire(s: VisualAssetSender) {
        if (running) return
        sender = s
        index = 0
        results.clear()
        maneuverInjected = false
        writeStarts = 0
        keepCount = 0
        preempted = false
        restartId = 0
        // D must inject a *different* structure than whatever is resident, or
        // the sender will just renew the lease instead of preempting.
        maneuverSeed = if (scenario == "D") 2 else 1
        producerMs = if (scenario == "C") 400L else 1000L
        running = true
        Log.i(TAG, "START scenario=$scenario fixtures=${LargeGuidanceFixtures.ALL.size}")
        when (scenario) {
            // C needs a resident maneuver before the card starts: that is the
            // asset whose lease the product renews while chunks are in flight.
            "C" -> {
                Log.i(TAG, "INJECT maneuver (pre-card, lease renewal)")
                maneuverInjected = true
                injectedAt = System.currentTimeMillis()
                s.observe(maneuver)
                startProducer()
                handler.postDelayed({ beginCards() }, 2500)
            }
            // W: A is transmitting, a maneuver takes the stage, and a *newer*
            // card arrives before A restarts. Only B may start; A must not
            // resurrect. One card per run.
            "W" -> {
                Log.i(TAG, "WATCH latest-card-wins A=${LargeGuidanceFixtures.ALL[0].name} " +
                    "B=${LargeGuidanceFixtures.ALL[4].name}")
                s.observeLarge(LargeGuidanceFixtures.ALL[0].asset())
            }
            else -> beginCards()
        }
    }

    /** The producer's own cadence: a fresh frame every second, same structure. */
    private val producerTick = object : Runnable {
        override fun run() {
            if (!running) return
            if (maneuverInjected) sender?.observe(maneuver)
            handler.postDelayed(this, producerMs)
        }
    }

    private fun startProducer() {
        handler.removeCallbacks(producerTick)
        handler.postDelayed(producerTick, producerMs)
    }

    private fun beginCards() {
        if (!running) return
        Log.i(TAG, "CARDS begin scenario=$scenario")
        sender?.observeLarge(LargeGuidanceFixtures.ALL[0].asset())
        // C renews the resident maneuver's lease while chunks flow; D injects
        // its maneuver only once chunks are actually in flight.
        if (scenario == "C") startProducer()
    }

    fun stop(reason: String) {
        if (!running) {
            MobileBitmapRuntime.largeCardTransportOnly = false
            return
        }
        running = false
        MobileBitmapRuntime.largeCardTransportOnly = false
        handler.removeCallbacksAndMessages(null)
        Log.i(TAG, "STOP $reason")
    }

    /** Fed from the sender's event stream; no polling, no side channel. */
    fun onEvent(e: JSONObject) {
        if (!running) return
        val ev = e.optString("event")
        if (ev.startsWith("LARGE_") || ev == "ACK") Log.i(TAG, "EV $ev ${e}")
        // Control frames only (OPEN/BEGIN/END/CLEAR/KEEP): chunk writes are
        // already covered by LARGE_WRITE_START, and this keeps the log readable.
        if (ev == "WRITE") {
            val op = e.optInt("opcode")
            if (op == 1 || op == 2 || op == 4 || op == 5 || op == 6) {
                if (op == 6) keepCount++
                Log.i(TAG, "CTL opcode=$op ${e}")
            }
            return
        }
        if (ev == "KEEP_REQUESTED") {
            Log.i(TAG, "CTL keep_requested ${e}")
            return
        }
        when (ev) {
            "LARGE_WRITE_START" -> {
                writeStarts++
                // D: the maneuver shows up two writes into the card, i.e. while
                // chunks are in flight, so the preempt lands at a chunk boundary.
                if (scenario == "D" && !maneuverInjected && writeStarts >= 3) {
                    maneuverInjected = true
                    injectedAt = System.currentTimeMillis()
                    Log.i(TAG, "INJECT maneuver mid-bulk at write=$writeStarts")
                    sender?.observe(maneuver)
                    startProducer()
                }
                // W: once the maneuver owns the stage, a newer card supersedes
                // the parked one. 120 ms is inside the maneuver's transmit window.
                if (scenario == "W" && !maneuverInjected && writeStarts >= 3) {
                    maneuverInjected = true
                    Log.i(TAG, "INJECT maneuver (W) at write=$writeStarts")
                    sender?.observe(maneuver)
                    handler.postDelayed({
                        Log.i(TAG, "INJECT newer card B=${LargeGuidanceFixtures.ALL[4].name}")
                        sender?.observeLarge(LargeGuidanceFixtures.ALL[4].asset())
                    }, 120)
                }
            }
            "LARGE_KEEP" -> keepCount++
            "LARGE_ABORT" -> {
                if (e.optString("reason").startsWith("MANEUVER_PREEMPT")) preempted = true
            }
            "LARGE_DEFINE" -> {
                if (scenario == "W") Log.i(TAG, "W_DEFINE bytes=${e.optInt("bytes")}")
                if (preempted && restartId == 0) {
                    restartId = e.optInt("assetId")
                    Log.i(TAG, "RESTART id=$restartId transfer=${e.opt("transferId")}")
                }
            }
            "LARGE_COMMITTED", "LARGE_FAILED", "LARGE_REJECTED", "LARGE_TIMEOUT" -> {
                val row = JSONObject()
                    .put("name", current().name)
                    .put("payload", e.opt("bytes") ?: current().payload.size)
                    .put("event", ev)
                    .put("status", e.opt("status"))
                    .put("transferMs", e.opt("transferMs"))
                    .put("defineToCommitMs", e.opt("defineToCommitMs"))
                    .put("assetId", e.opt("assetId"))
                results.add(row)
                Log.i(TAG, "RESULT $row")
                if (scenario == "W") {
                    running = false
                    MobileBitmapRuntime.largeCardTransportOnly = false
                    handler.removeCallbacksAndMessages(null)
                    Log.i(TAG, "DONE scenario=W committedPayload=${row.opt("payload")}")
                    return
                }
                handler.removeCallbacks(producerTick)
                handler.postDelayed({ advance() }, HOLD_MS)
            }
        }
    }

    fun summary(): JSONObject = JSONObject()
        .put("running", running)
        .put("scenario", scenario)
        .put("sent", index)
        .put("keeps", keepCount)
        .put("preempted", preempted)
        .put("restartId", restartId)
        .put("results", org.json.JSONArray(results.toString()))

    private fun current() = LargeGuidanceFixtures.ALL[index.coerceIn(0, LargeGuidanceFixtures.ALL.size - 1)]

    private fun advance() {
        if (!running) return
        val next = index + 1
        if (next >= LargeGuidanceFixtures.ALL.size) {
            running = false
            MobileBitmapRuntime.largeCardTransportOnly = false
            Log.i(TAG, "DONE scenario=$scenario keeps=$keepCount preempted=$preempted restartId=$restartId")
            return
        }
        index = next
        Log.i(TAG, "NEXT ${current().name} ${current().payload.size}B")
        sender?.observeLarge(current().asset())
        if (scenario == "C" || scenario == "D") startProducer()
    }
}
