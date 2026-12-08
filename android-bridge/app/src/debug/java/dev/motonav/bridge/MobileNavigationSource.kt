package dev.motonav.bridge
import org.json.JSONObject

/** Captures its owner at subscription creation, never at callback delivery. No BLE dependency. */
class MobileNavigationSource(private val token: SourceToken, private val activeOwner: () -> SourceToken?,
    private val commit: (SourceToken, () -> Unit) -> Boolean, private val onChanged: () -> Unit,
    subscribe: ((JSONObject) -> Unit) -> (() -> Unit), private val log: MobileDecisionLog,
    private val clock: () -> CaptureTime, private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val visualInputs:VisualTurnInputStore?=null, private val visualPublishing:VisualTurnPublishing?=null,
    private val trafficLights:MobileTrafficLightState?=null) : NormalizedSource {
    companion object {
        /** Guidance TTL used by the expiry scheduler below; mirrored here for evidence reports. */
        const val OBSERVATION_TTL_MS = 3000L
    }
    private val state = MobileNavigationState()
    private var closed = false
    private var cancelExpiry: (() -> Unit)? = null
    private var cancelVisualExpiry:(()->Unit)?=null
    private var visualTimerGeneration=0L
    private var publicationBoundaryMs=Long.MIN_VALUE
    private var visualLeaseExpiryMs:Long?=null
    private var acceptedProducerMs:Long?=null
    private var priorNavigation:Navigation?=null
    private var priorDistanceKind:String?=null
    private var seenCapture:VisualCaptureToken?=visualInputs?.snapshot()?.currentCapture
    private var visualKey:Triple<String,String,String>?=null
    private val frameDecisions=java.util.IdentityHashMap<SourceFrame,FusionDecision>()
    private val maneuvers=ManeuverIdentityTracker()
    private val unsubscribe = subscribe { tree ->
        if (!closed) {
            val time = CaptureTime(tree.optLong("wallClockMs"), tree.optLong("elapsedRealtimeMs"))
            var result = AmapMobileAdapter.parse(tree)
            if (maxOf(result.navigation?.road?.toByteArray(Charsets.UTF_8)?.size ?: 0,
                    result.partialNavigation?.road?.toByteArray(Charsets.UTF_8)?.size ?: 0) > 384)
                result = result.copy(accepted=false, reason="WIRE_TARGET_TOO_LONG", navigation=null,partialNavigation=null)
            var normalized: UnifiedState? = null
            var changed = false
            val admitted = commit(token) {
                val wasActive = state.navigationSessionActive
                changed = state.observe(result, time.elapsedRealtimeMs)
                if(changed && result.marker!="PRESENT" && !(wasActive && result.marker=="OCCLUDED")) {
                    trafficLights?.clear(owner=token)
                    visualInputs?.snapshot()?.currentCapture?.let {
                        visualInputs.dirty(it,clock().elapsedRealtimeMs,"M1_NAV_MARKER_UNAVAILABLE")
                    }
                }
                if (changed) {
                    if (!result.accepted || !wasActive || result.navigation?.road!=priorNavigation?.road ||
                        result.distanceKind!=priorDistanceKind ||
                        ((result.navigation?.nextDistance ?: Int.MIN_VALUE)>(priorNavigation?.nextDistance ?: Int.MAX_VALUE)) ||
                        result.navigation?.turn!=priorNavigation?.turn) invalidateVisual(clock().elapsedRealtimeMs)
                    priorNavigation=if(result.accepted)result.navigation else null;priorDistanceKind=result.distanceKind
                    if (result.health.trigger == "m1_service_connected") log.recordLifecycle(token, clock(), "COLLECTOR_CONNECTED")
                    cancelExpiry?.invoke(); cancelExpiry = null
                    if (result.accepted) {
                        if (!wasActive) log.recordLifecycle(token, clock(), "NAV_UI_RECOVERED")
                        val id = result.observationId
                        val remaining = (3000 - (clock().elapsedRealtimeMs - time.elapsedRealtimeMs)).coerceAtLeast(0)
                        cancelExpiry = schedule(remaining) { expire(id) }
                    } else {
                        if (result.health.trigger == "m1_service_disconnected") log.recordLifecycle(token, clock(), "COLLECTOR_DISCONNECTED")
                        if (wasActive) log.recordLifecycle(token, clock(), "NAV_UI_UNAVAILABLE:${result.reason}")
                    }
                } else result = result.copy(accepted=false, reason="OBSERVATION_NOT_NEW")
                normalized = state.frame("observation", 0, clock().elapsedRealtimeMs).state
                updateVisual(clock().elapsedRealtimeMs)
            }
            val maneuverId=maneuvers.observe(result.navigation ?: result.partialNavigation)
            log.recordObservation(token, activeOwner(), result, time, normalized,
                if (admitted && changed) "REPLACE_OR_CLEAR" else "NONE", maneuverId)
            if (admitted && changed) onChanged()
        }
    }
    private val unsubscribeVisual=visualInputs?.subscribe {inputs->
        if(!closed && inputs.currentCapture!=seenCapture)trafficLights?.clear(owner=token)
        else if(!closed && !MobileTrafficLightEligibility.allows(inputs,token,clock().elapsedRealtimeMs))
            trafficLights?.invalidate(inputs.eligibility?.reason?.takeUnless {it=="ELIGIBLE"} ?: "TRAFFIC_ELIGIBILITY_STALE",owner=token)
        visualChanged(inputs.currentCapture!=seenCapture).also {seenCapture=inputs.currentCapture}
    }
    private val unsubscribePublishing=visualPublishing?.subscribe {change->
        if(change.before?.owner==token || change.after?.owner==token) {
            if(!closed && activeOwner()==token)log.recordVisualPublishing(token,clock(),change)
            visualChanged(true)
        }
    }
    private val unsubscribeTraffic=trafficLights?.subscribe {if(!closed&&activeOwner()==token)onChanged()}
    private fun invalidateVisual(nowMs:Long) {publicationBoundaryMs=maxOf(publicationBoundaryMs,nowMs+1)}
    private fun fusion(base:UnifiedState,nowMs:Long):FusionDecision? {
        val inputs=visualInputs?.snapshot() ?: return null
        val enabled=activeOwner()==token && visualPublishing?.enabledFor(token,inputs.currentCapture)==true
        // 即使旧到期回调被延迟，消费新资格前也先封闭已过期的资格租期。
        // 刷新 context 不能替代新的视觉 producer，不能复活已撤销的箭头。
        visualLeaseExpiryMs?.let {due->if(nowMs>=due) {
            invalidateVisual(due);visualLeaseExpiryMs=null;acceptedProducerMs=null
        }}
        val decision=MobileVisualTurnFusion.evaluate(base,inputs,nowMs,token,enabled,publicationBoundaryMs)
        if(decision.usedVisual) {
            val e=inputs.eligibility!!;val s=inputs.sample!!
            visualLeaseExpiryMs=minOf(s.producerElapsedMs!!+MobileVisualTurnFusion.OBSERVATION_EXPIRY_MS,
                e.readElapsedMs+MobileVisualTurnFusion.CACHE_MAX_AGE_MS,e.m1ObservedAtMs!!+MobileVisualTurnFusion.M1_MAX_AGE_MS)
            acceptedProducerMs=s.producerElapsedMs
        } else if(visualLeaseExpiryMs!=null) {
            invalidateVisual(maxOf(nowMs,acceptedProducerMs ?: nowMs));visualLeaseExpiryMs=null;acceptedProducerMs=null
        }
        return decision
    }
    private fun visualChanged(boundary:Boolean) {
        if(closed)return
        var changed=false
        commit(token) {
            val now=clock().elapsedRealtimeMs
            if(boundary)invalidateVisual(now)
            changed=updateVisual(now)
        }
        if(changed)onChanged()
    }
    // 取帧和定时器仅消费不可变缓存；此处没有 Accessibility/window 查询。
    private fun updateVisual(nowMs:Long):Boolean {
        val base=state.frame("visual-notification",0,nowMs).state
        val decision=fusion(base,nowMs) ?: return false
        val next=Triple(base.context,decision.finalTurn,decision.reason)
        val changed=next!=visualKey;visualKey=next
        cancelVisualExpiry?.invoke();cancelVisualExpiry=null
        val generation=++visualTimerGeneration
        if(decision.usedVisual) {
            val due=visualLeaseExpiryMs!!
            cancelVisualExpiry=schedule((due-nowMs).coerceAtLeast(0)) {
                if(!closed && generation==visualTimerGeneration)visualChanged(false)
            }
        }
        return changed
    }
    private fun expire(observationId: String) {
        if (closed) return
        val time = clock(); var changed = false
        val admitted = commit(token) {
            if (state.observationId == observationId) {
                val age = state.ageMs(time.elapsedRealtimeMs) ?: return@commit
                if (age in 0 until 3000) { cancelExpiry = schedule(3000-age) { expire(observationId) }; return@commit }
                if(age < 0)state.clear("CLOCK_REVERSED") else state.expireGuidance("OBSERVATION_STALE")
                invalidateVisual(time.elapsedRealtimeMs);updateVisual(time.elapsedRealtimeMs)
                log.recordLifecycle(token, time, state.cause); changed = true
            }
        }
        if (!admitted) log.recordLifecycle(token, time, "SOURCE_GENERATION_MISMATCH")
        if (changed) onChanged()
    }
    override fun frame(session: String, seq: Long, nowMs: Long):SourceFrame {
        val base=state.frame(session,seq,nowMs)
        val decision=fusion(base.state,nowMs)
        val navigation=base.state.navigation?.copy(turn=decision?.finalTurn ?: base.state.navigation.turn)
        val tlGate=MobileTrafficLightEligibility.allows(visualInputs?.snapshot(),token,nowMs)
        if(base.state.context!="nav")trafficLights?.clear(owner=token)
        else if(!tlGate)trafficLights?.invalidate(visualInputs?.snapshot()?.eligibility?.reason?.takeUnless {it=="ELIGIBLE"}
            ?: "TRAFFIC_ELIGIBILITY_STALE",owner=token)
        val lamps=if(base.state.context=="nav" && tlGate)listOfNotNull(trafficLights?.light(token,nowMs)) else emptyList()
        val display=if(lamps.isEmpty())DisplayPolicy.decide(navigation,emptyList()) else
            DisplayDecision("COMBO","MOBILE_PRIMARY_VISUAL_LIGHT_UNASSOCIATED",lights=lamps)
        val frame=SourceFrame(base.state.copy(navigation=navigation,lights=lamps),display)
        if(frameDecisions.size>=32)frameDecisions.clear()
        if(decision!=null)frameDecisions[frame]=decision
        return frame
    }
    override fun publication(frame: SourceFrame, time: CaptureTime, origin: String) {
        log.recordPublication(token, frame, time, origin, frame.state.session,
            if (origin == "ble") frame.state.sequence else null, state.observationId, state.cause, state.ageMs(time.elapsedRealtimeMs),
            frameDecisions.remove(frame))
    }
    override fun status() = "${state.cause} · marker=${state.metadata?.marker ?: "--"}\n" +
        "root=${state.metadata?.health?.rootSource ?: "--"} · ${state.metadata?.health?.status ?: "--"}\n" +
        "generation=${token.generation} · distance=${state.metadata?.distanceKind ?: "--"} · ETA=${state.metadata?.etaText ?: "--"}\n" +
        "日志丢失=${log.health.dropped} / 异常=${log.health.failures} / 截断=${log.truncatedFields}"
    override fun close(reason: String) {
        if (closed) return
        closed = true; cancelExpiry?.invoke();cancelVisualExpiry?.invoke();visualTimerGeneration++
        unsubscribe();unsubscribeVisual?.invoke();unsubscribePublishing?.invoke();unsubscribeTraffic?.invoke();trafficLights?.clear(owner=token)
        visualPublishing?.disableForOwner(token,reason);state.clear(reason);frameDecisions.clear()
        log.recordLifecycle(token, clock(), reason); log.close()
    }
}
