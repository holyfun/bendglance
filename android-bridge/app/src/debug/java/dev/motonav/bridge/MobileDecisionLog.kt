package dev.motonav.bridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Small immutable records only; no trees, images, or changes to Blackbox. */
class MobileDecisionLog(private val directory: File, private val maxBytes: Long = 10L * 1024 * 1024,
    private val writer: BackgroundWriter = sharedWriter,
    private val sink: (String) -> Unit = {}, private val ev1:MobileEv1Evidence=MobileEv1Evidence.shared) : MobileEv1Log {
    companion object {
        private val sharedWriter by lazy { BackgroundWriter(128, "amap-mobile-m1-log") }
        internal fun recoverSeal(directory:File,runId:String,destination:File,done:(JSONObject)->Unit) =
            sharedWriter.control {done(ev1RecoverySeal(directory,runId,destination))}
    }
    private var closed = false
    override val health = WriteHealth()
    override val ev1Closed get()=closed
    private val truncated = AtomicLong()
    val truncatedFields get() = truncated.get()
    private fun owner(token: SourceToken?): Any = token?.let { JSONObject().put("instanceId", it.instanceId)
        .put("source", it.source).put("generation", it.generation) } ?: JSONObject.NULL
    private fun row(kind: String, time: CaptureTime) = JSONObject().put("schema", 1).put("kind", kind)
        .put("wallTimeMs", time.wallTimeMs).put("elapsedRealtimeMs", time.elapsedRealtimeMs)
        // Mode identity rides on every record, so a run can never be relabelled afterwards.
        .put("navigationMode", NavigationRunContext.declared().id)
        .put("testEnv", NavigationRunContext.testEnv() ?: JSONObject.NULL)
        // Which APK wrote this row. The device is shared with other workstreams and debug builds
        // reuse the same applicationId, so a correct-looking log is not proof it came from this one.
        .put("buildId", BuildConfig.EV1_BUILD_ID)
    fun recordObservation(token: SourceToken, activeOwner: SourceToken?, result: MobileParseResult,
        time: CaptureTime, state: UnifiedState?, effect: String, maneuverId: String? = null) = safe {
        val mismatch = token != activeOwner
        val h = result.health
        row("observation", time).apply {
            if (effect == "VISUAL_EVIDENCE_ONLY") {
                put("declaredNavigationMode", getString("navigationMode"))
                put("navigationMode", result.mode.id)
                put("testEnv", result.mode.testEnv ?: JSONObject.NULL)
            }
        }.put("observationId", result.observationId)
            .put("capturedOwner", owner(token)).put("activeOwner", owner(activeOwner))
            .put("accepted", !mismatch && result.accepted).put("parserReason", result.reason)
            .put("reason", if (mismatch) "SOURCE_GENERATION_MISMATCH" else result.reason)
            .put("marker", result.marker).put("stateEffect", if (mismatch) "NONE" else effect)
            .put("navigationSessionActive", !mismatch && state?.context == "nav")
            .put("degradedReadErrors", JSONArray(result.degradedReadErrors.take(32)))
            .put("windowCapabilities",result.windowDiagnostics ?: JSONObject.NULL)
            .put("root", JSONObject().put("rootSource", h.rootSource).put("packageName", h.packageName ?: JSONObject.NULL)
                .put("status", h.status).put("truncated", h.truncated).put("readErrors", JSONArray(h.readErrors.take(32)))
                .put("screenInteractive", h.screenInteractive).put("locked", h.locked)
                .put("externalWindowPresent",h.externalWindowPresent).put("activePackage", h.activePackage ?: JSONObject.NULL).put("trigger", h.trigger ?: JSONObject.NULL))
            .put("parsed", JSONObject().put("distanceKind", result.distanceKind)
                .put("distanceText", result.distanceText ?: JSONObject.NULL).put("etaText", result.etaText ?: JSONObject.NULL)
                .put("navigation", result.navigation?.let { navigation(it) } ?: JSONObject.NULL))
            .put("partialNavigation", result.partialNavigation?.let { navigation(it) } ?: JSONObject.NULL)
            .put("scene", result.scene?.json() ?: JSONObject.NULL)
            .put("navigationContext", navigationContext(result, time, maneuverId))
            .put("normalized", if (mismatch) JSONObject.NULL else state?.let { normalized(it) } ?: JSONObject.NULL)
    }
    fun recordPublication(token: SourceToken, frame: SourceFrame, time: CaptureTime, origin: String,
        session: String, seq: Long?, observationId: String?, cause: String? = null, observationAgeMs: Long? = null,
        fusion:FusionDecision?=null) = safe {
        row("publication", time).put("owner", owner(token)).put("origin", origin).put("session", session)
            .put("seq", if (origin == "ble") seq ?: JSONObject.NULL else JSONObject.NULL)
            .put("observationId", observationId ?: JSONObject.NULL).put("normalized", normalized(frame.state))
            .put("policy", JSONObject().put("mode", frame.decision.mode).put("reason", frame.decision.reason))
            .put("cause", cause ?: JSONObject.NULL).put("observationAgeMs", observationAgeMs ?: JSONObject.NULL)
            .put("delivery", if (origin == "ble") "FRAME_PREPARED" else "PREVIEW_ONLY")
            .put("visualFusion",fusion?.let { visualFusion(it) } ?: JSONObject.NULL)
    }
    /**
     * The SIM-RIDE-02 output set: value + where it came from + how old it is.
     * A field missing from the tree is NOT_PRESENT, never a silent null.
     */
    private fun navigationContext(result: MobileParseResult, time: CaptureTime, maneuverId: String?) = JSONObject()
        .put("maneuverId", maneuverId ?: JSONObject.NULL)
        .put("nextRoad", contextField(result, "road", result.navigation?.road))
        .put("nextDistance", contextField(result, "nextDistance", result.distanceText)
            .put("meters", result.navigation?.nextDistance ?: JSONObject.NULL))
        .put("remainTime", contextField(result, "remainTime", result.navigation?.remainTime?.toString())
            .put("seconds", result.navigation?.remainTime ?: JSONObject.NULL))
        .put("remainDistance", contextField(result, "remainDistance", result.navigation?.remainDistance?.toString())
            .put("meters", result.navigation?.remainDistance ?: JSONObject.NULL))
        .put("eta", contextField(result, "eta", result.etaText))
        .put("provenance", JSONObject()
            .put("observationId", result.observationId)
            .put("rootSource", result.health.rootSource)
            .put("packageName", result.health.packageName ?: JSONObject.NULL)
            .put("treeStatus", result.health.status)
            .put("activePackage", result.health.activePackage ?: JSONObject.NULL)
            .put("externalWindowPresent", result.health.externalWindowPresent)
            .put("screenInteractive", result.health.screenInteractive)
            .put("trigger", result.health.trigger ?: JSONObject.NULL)
            .put("navigationMode", result.mode.id))
        .put("freshness", JSONObject()
            .put("capturedAtElapsedMs", result.capturedElapsedMs ?: JSONObject.NULL)
            .put("recordedAtElapsedMs", time.elapsedRealtimeMs)
            .put("captureLatencyMs", result.capturedElapsedMs?.let { time.elapsedRealtimeMs - it } ?: JSONObject.NULL)
            .put("guidanceExpiresAtElapsedMs",
                result.capturedElapsedMs?.let { it + MobileNavigationSource.OBSERVATION_TTL_MS } ?: JSONObject.NULL))

    private fun contextField(result: MobileParseResult, key: String, value: String?): JSONObject {
        val rects = result.semanticRegions[key]
        val bounds = JSONArray().also { array ->
            rects?.forEach { array.put(JSONArray(listOf(it.left, it.top, it.right, it.bottom))) }
        }
        return JSONObject().put("value", value ?: JSONObject.NULL)
            .put("status", if (value != null) "PRESENT" else "NOT_PRESENT")
            .put("paths", result.semanticPaths[key]?.let { JSONArray(it) } ?: JSONObject.NULL)
            .put("bounds", if (bounds.length() > 0) bounds else JSONObject.NULL)
    }
    private fun visualFusion(d:FusionDecision)=JSONObject().put("enabled",d.enabled).put("baseTurn",d.baseTurn)
        .put("finalTurn",d.finalTurn).put("usedVisual",d.usedVisual).put("reason",d.reason)
        .put("frameAgeMs",d.frameAgeMs ?: JSONObject.NULL).put("cacheAgeMs",d.cacheAgeMs ?: JSONObject.NULL)
        .put("m1AgeMs",d.m1AgeMs ?: JSONObject.NULL).put("score",d.score?.takeIf {it.isFinite()} ?: JSONObject.NULL)
        .put("margin",d.margin?.takeIf {it.isFinite()} ?: JSONObject.NULL)
        .put("publicationBoundaryMs",d.publicationBoundaryMs ?: JSONObject.NULL)
        .put("requiredProducerBoundaryMs",d.requiredProducerBoundaryMs ?: JSONObject.NULL)
        .put("frameIdentity",d.frameIdentity?.let {i->JSONObject().put("owner",owner(i.owner))
            .put("sessionEpoch",i.capture.sessionEpoch).put("captureGeneration",i.capture.generation)
            .put("ordinal",i.ordinal).put("producerElapsedMs",i.producerElapsedMs ?: JSONObject.NULL)} ?: JSONObject.NULL)
    fun recordVisualPublishing(token:SourceToken,time:CaptureTime,change:VisualPublishingChange)=safe {
        row("visual_publishing",time).put("owner",owner(token)).put("reason",change.reason).put("enabled",change.after!=null)
            .put("binding",change.after?.let {b->JSONObject().put("owner",owner(b.owner)).put("sessionEpoch",b.capture.sessionEpoch)
                .put("captureGeneration",b.capture.generation)} ?: JSONObject.NULL)
    }
    fun recordLifecycle(token: SourceToken?, time: CaptureTime, reason: String) = safe {
        row("lifecycle", time).put("owner", owner(token)).put("reason", reason)
    }
    private fun navigation(n: Navigation) = JSONObject().put("turn", n.turn).put("next", n.nextDistance ?: JSONObject.NULL)
        .put("road", n.road ?: JSONObject.NULL).put("remain", n.remainDistance ?: JSONObject.NULL)
        .put("time", n.remainTime ?: JSONObject.NULL)
    private fun normalized(s: UnifiedState) = JSONObject().put("session", s.session).put("seq", s.sequence)
        .put("ctx", s.context).put("nav", s.navigation?.let { navigation(it) } ?: JSONObject.NULL)
        .put("lights", JSONArray().apply {s.lights.forEach {l->put(JSONObject().put("dir",l.direction).put("color",l.color)
            .put("sec",l.seconds ?: JSONObject.NULL).put("ageMs",l.ageMs))}}).put("theme", s.theme)
    private fun bounded(value: Any?): Any? = when(value) {
        is String -> if (value.length <= 512) value else { truncated.incrementAndGet(); value.take(512) }
        is JSONObject -> JSONObject().apply { value.keys().forEach { put(it, bounded(value.get(it))) } }
        is JSONArray -> JSONArray().apply { for (i in 0 until value.length()) put(bounded(value.get(i))) }
        else -> value
    }
    private fun safe(critical:Boolean=false,build: () -> JSONObject) {
        if (closed && !critical) { health.drop(); return }
        try {
            val line = ev1.decorate("m1",bounded(build()) as JSONObject).put("droppedBeforeAdmission", health.dropped)
                .put("failuresBeforeAdmission", health.failures).put("truncatedFields", truncatedFields).toString() + "\n"
            val bytes = line.toByteArray(Charsets.UTF_8)
            val write = {
                check(bytes.size <= maxBytes) { "Record exceeds file limit" }
                check(directory.isDirectory || directory.mkdirs()) { "Cannot create decision log directory" }
                val current = File(directory, "decisions.jsonl")
                if (current.length() + bytes.size > maxBytes) {
                    val previous = File(directory, "decisions.previous.jsonl")
                    check(!previous.exists() || previous.delete()) { "Cannot remove previous decision log" }
                    check(current.renameTo(previous)) { "Cannot rotate decision log" }
                }
                current.appendBytes(bytes)
                if(critical)java.io.RandomAccessFile(current,"rw").use {it.fd.sync()}
            }
            if(critical)writer.control(health,write) else writer.submit(health,write)
            RideCaptureRuntime.semantic(JSONObject(line))
            sink(line.trimEnd())
        } catch (e: Exception) { health.fail(e) }
    }
    override fun recordSync(row:JSONObject)=safe(true) {JSONObject(row.toString())}
    override fun flush(done: () -> Unit) = writer.control(health, done)
    override fun seal(runId:String,destination:File,expectedRecords:Long,done:(JSONObject)->Unit) {
        try {writer.control(health) {
            val result=try {ev1SealLog(directory,runId,destination,expectedRecords)}
                catch(e:Exception) {health.fail(e);JSONObject().put("error",e.toString())}
            done(result.put("health",ev1Health(health).put("truncatedFields",truncatedFields)))
        }} catch(e:Exception) {health.fail(e);done(JSONObject().put("error",e.toString()).put("health",ev1Health(health)))}
    }
    fun close() {
        if (closed) return
        closed = true
        writer.control(health) {
            if (directory.isDirectory || directory.mkdirs()) File(directory, "health.json").writeText(JSONObject()
                .put("dropped", health.dropped).put("failures", health.failures).put("lastError", health.lastError ?: JSONObject.NULL)
                .put("truncatedFields", truncatedFields).toString())
        }
        // One process queue serializes old source close and new source rotation.
        if (writer !== sharedWriter) writer.close()
    }
}
