package dev.motonav.bridge
import org.json.JSONObject
import org.json.JSONArray

internal fun visualRectJson(r:VisualRect?):Any=r?.let {JSONObject().put("left",it.left).put("top",it.top)
    .put("right",it.right).put("bottom",it.bottom).put("width",it.width).put("height",it.height)} ?: JSONObject.NULL
internal fun visualScoreJson(s:VisualTemplateScore?):Any=s?.let {JSONObject().put("class",it.semantic)
    .put("score",it.score).put("templateId",it.templateId)} ?: JSONObject.NULL
internal fun visualObservationJson(p:VisualObservation,seq:Long,now:Long,wall:Long,owner:SourceToken?,hint:JSONObject):JSONObject {
    val c=p.context;val f=p.frame;val cls=p.classification
    return JSONObject().put("schema","mobile-m2b-visual-v1").put("kind",if(f.rawTimestampNs>0) "frame" else "availability")
        .put("runId",f.token.sessionEpoch).put("sessionEpoch",f.token.sessionEpoch).put("captureGeneration",f.token.generation)
        .put("debugSeq",seq).put("wallTimeMs",wall).put("elapsedRealtimeMs",now)
        .put("producerTimestampNs",if(f.rawTimestampNs>0) f.rawTimestampNs else JSONObject.NULL)
        .put("producerElapsedMs",f.producerElapsedMs ?: JSONObject.NULL).put("acquiredElapsedRealtimeMs",f.acquiredElapsedMs)
        .put("frameAgeMs",f.producerElapsedMs?.let {now-it} ?: JSONObject.NULL).put("clockCompatibility",f.clockDomain)
        .put("capturedOwner",layoutOwner(c.owner)).put("activeOwner",layoutOwner(owner))
        .put("m1Owner",layoutOwner(c.m1Owner)).put("m1Marker",c.m1Marker)
        .put("m1ObservationId",c.m1ObservationId ?: JSONObject.NULL).put("currentMarker",c.marker)
        .put("rootReadable",c.rootHealthy).put("m1RootReadable",c.m1Healthy).put("contextReadReason",c.readReason ?: JSONObject.NULL)
        .put("m1ObservationAgeMs",c.m1ObservedAtMs?.let {now-it} ?: JSONObject.NULL).put("contextAgeMs",now-c.readElapsedMs)
        .put("rootPackage",c.rootPackage ?: JSONObject.NULL).put("activePackage",c.activePackage ?: JSONObject.NULL)
        .put("screenInteractive",c.screenInteractive).put("locked",c.locked).put("confirmation",c.confirmation)
        .put("eligibilityAtStart",p.initialEligibility.eligible).put("eligibility",p.turn!=VisualTurn.UNAVAILABLE)
        .put("eligibilityReason",if(p.turn==VisualTurn.UNAVAILABLE)p.reason else "ELIGIBLE")
        .put("viewport",visualRectJson(c.display)).put("ROI",visualRectJson(p.roi))
        .put("captureViewportLTRB",JSONArray(listOf(0,0,f.width,f.height)))
        .put("displayViewportLTRB",c.display?.let {JSONArray(listOf(it.left,it.top,it.right,it.bottom))} ?: JSONObject.NULL)
        .put("relativeRoiLTRB",JSONArray(listOf(.045,.048,.19,.12)))
        .put("top1",visualScoreJson(cls?.top1)).put("top2",visualScoreJson(cls?.top2)).put("margin",cls?.margin ?: JSONObject.NULL)
        .put("experimentalStraight",JSONObject().put("score",cls?.experimentalStraight?.score ?: JSONObject.NULL)
            .put("templateId",cls?.experimentalStraight?.templateId ?: JSONObject.NULL)
            .put("candidate",cls?.experimentalStraight?.let {it.score>=.99 && it.score>(cls.top1?.score ?: 0.0)} ?: JSONObject.NULL)
            .put("validatedClass",false))
        .put("classification",p.turn.name).put("rejectReason",p.reason).put("processingMs",p.processingMs)
        .put("quality",JSONObject().put("whiteRatio",cls?.whiteRatio ?: JSONObject.NULL).put("grayCoreRatio",cls?.grayCoreRatio ?: JSONObject.NULL)
            .put("maskSha256",cls?.packedMask?.let(::visualSha) ?: JSONObject.NULL))
        .put("error",p.error ?: JSONObject.NULL).put("m2aLayoutHint",hint).put("windowEligibility",c.windowEligibility ?: JSONObject.NULL)
        // 到达语义可观测：下一次真实到达时，即使旗子仍被拒，也能证明闸门是否命中。
        .put("guidanceRoad",c.guidanceRoad ?: JSONObject.NULL).put("arrivalGuidance",c.arrivalGuidance)
}
