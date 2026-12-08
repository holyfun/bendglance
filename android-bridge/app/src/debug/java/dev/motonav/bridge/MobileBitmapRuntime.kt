package dev.motonav.bridge

import android.util.Log
import android.os.SystemClock
import org.json.JSONObject

/** 仅缓存/Gate/token复核；不得同步查询窗口树。 */
object MobileBitmapRuntime {
 const val PUBLISHING_DEFAULT=true
 var mode=false;private set
 var productMode=false;private set
 private var capture:VisualCaptureToken?=null;private var owner:SourceToken?=null
 private var boundCapture:VisualCaptureToken?=null;private var boundOwner:SourceToken?=null
 var latest:BitmapExtraction?=null;private set
 /** TEST-ONLY switch used by LargeGuidanceDebugRun; never set in product flow. */
 @Volatile var largeCardTransportOnly=false
 /** 只读观察：最近一次到达位图管线的实际帧；仅用于状态展示，不参与任何判定。 */
 @Volatile var frameObservation:FrameEvidence?=null;private set
 private var listening=false
 val transport=VisualAssetSender({SystemClock.elapsedRealtime()},{eligible()}){r->
  LargeGuidanceDebugRun.onEvent(r)
  // P3: only LARGE_COMMITTED (status=1) completes a producer offer; nothing
  // else in this stream may be read as "on the panel".
  LargeCardRuntime.onSenderEvent(r)
  // Sender card rows only ever reached the decision file, so a panel that
  // cleared after commit left no trace in logcat. Mirror the low-rate card
  // events (never the per-chunk WRITE rows) so a device log explains itself.
  val e=r.optString("event")
  if(e in CARD_LOG_EVENTS)Log.d("MotoNavLargeCard",r.toString())
  // WB07D: the deterministic fixture driver owns its own pipeline, so a commit
  // can only be matched by the offer that produced it in the same run.
  LargeCardFixtureRun.onSenderEvent(r)
  val log=MobileVisualRuntime.log
  if(r.optString("event")=="CLEAR_REQUESTED" && r.optString("reason")=="ELIGIBILITY_FAILED") {
   val i=MobileVisualRuntime.inputs.snapshot();val e=i.eligibility;val now=SystemClock.elapsedRealtime()
   r.put("eligibilityEvidence",JSONObject().put("reason",e?.reason ?: "NO_SNAPSHOT")
    .put("eligible",e?.eligible ?: false).put("readAgeMs",e?.let {now-it.readElapsedMs} ?: JSONObject.NULL)
    .put("m1AgeMs",e?.m1ObservedAtMs?.let {now-it} ?: JSONObject.NULL)
    .put("ownerMatches",owner!=null&&owner==MobileEv1Evidence.shared.owner()&&e?.owner==owner&&e?.m1Owner==owner)
    .put("captureMatches",capture!=null&&i.currentCapture==capture&&e?.capture==capture)
    .put("bindingMatches",boundCapture==capture&&boundOwner==owner))
  }
  if(mode&&log!=null&&!log.ev1Closed){r.put("wallTimeMs",System.currentTimeMillis()).put("sessionEpoch",capture?.sessionEpoch)
   .put("captureGeneration",capture?.generation).put("capturedOwner",layoutOwner(owner)).put("pipelineMode","BITMAP");log.record(r)}
 }
 init {transport.contextTimingGap={timingOnlyGap()}}
 private fun timingOnlyGap():Boolean {
  val now=SystemClock.elapsedRealtime();val i=MobileVisualRuntime.inputs.snapshot();val e=i.eligibility ?: return false
  // A timing lapse is not a lifecycle/occlusion exemption. Never retain across a false UI Gate.
  return mode && boundCapture==capture && boundOwner==owner && owner!=null &&
   owner==MobileEv1Evidence.shared.owner() && i.currentCapture==capture && i.captureOwner==owner &&
   e.capture==capture && e.owner==owner && e.m1Owner==owner && (e.eligible || e.reason=="CONTEXT_REFRESH_PENDING") &&
   now>=e.readElapsedMs && e.m1ObservedAtMs?.let {now>=it}==true
 }
 fun begin(token:VisualCaptureToken,captured:SourceToken?,product:Boolean=false){
  productMode=product
  // Observer only: the attempt log records *why* eligibility went away; the
  // sender's gate stays the single boolean it always was.
  transport.eligibilityReason={eligibilityReasonCode()}
  transport.disable("NEW_CAPTURE");mode=true;capture=token;owner=captured;boundCapture=null;boundOwner=null;latest=null;frameObservation=null
  MobileVisualRuntime.publishing.disable("M2C_BITMAP_MODE")
  if(!listening){listening=true;MobileVisualRuntime.inputs.subscribe{v->
   if(mode&&(v.currentCapture!=capture||MobileEv1Evidence.shared.owner()!=owner)){disable("OWNER_CAPTURE_BOUNDARY")}
   else if(mode&&v.eligibility?.eligible!=true&&transport.enabled)transport.invalidate(if(v.eligibility?.reason=="CONTEXT_REFRESH_PENDING")"CONTEXT_REFRESH_PENDING" else "ELIGIBILITY_FAILED")
  }}
 }
 private fun eligible():Boolean {
  // TEST-ONLY: the transport fixture run has no producer, so the EV1 eligibility
  // gate cannot be satisfied. Only the producer gate is relaxed; the BLE queue,
  // MTU, write mode and session fences stay exactly as the product uses them.
  if(largeCardTransportOnly)return true
  val now=SystemClock.elapsedRealtime();val i=MobileVisualRuntime.inputs.snapshot();val e=i.eligibility ?: return false
  return mode&&boundCapture==capture&&boundOwner==owner&&owner!=null&&owner==MobileEv1Evidence.shared.owner()&&authorityActive(owner)&&
   i.currentCapture==capture&&i.captureOwner==owner&&e.capture==capture&&e.owner==owner&&e.m1Owner==owner&&e.eligible&&
   now>=e.readElapsedMs&&now-e.readElapsedMs<750&&e.m1ObservedAtMs?.let{now>=it&&now-it<1500}==true
 }
 /**
  * Read-only restatement of [eligible]'s individual conditions, for the attempt
  * log only. It never feeds a decision: if it drifts, the gate is still right and
  * only the recorded reason is wrong. Returns "ELIGIBLE" when nothing is wrong.
  */
 private fun eligibilityReasonCode():String{
  val i=MobileVisualRuntime.inputs.snapshot();val e=i.eligibility
  if(!mode)return "MODE_OFF"
  if(owner==null)return "SOURCE_UNAVAILABLE"
  if(owner!=MobileEv1Evidence.shared.owner())return "SOURCE_GENERATION_MISMATCH"
  if(!authorityActive(owner))return "NAV_AUTHORITY_INACTIVE"
  if(boundCapture!=capture||boundOwner!=owner)return "BINDING_MISMATCH"
  if(i.currentCapture!=capture)return "CAPTURE_BOUNDARY"
  if(i.captureOwner!=owner)return "CAPTURE_OWNER_MISMATCH"
  if(e==null)return "NO_SNAPSHOT"
  if(e.capture!=capture)return "ELIGIBILITY_CAPTURE_MISMATCH"
  if(e.owner!=owner||e.m1Owner!=owner)return "ELIGIBILITY_OWNER_MISMATCH"
  if(!e.eligible)return e.reason
  val now=SystemClock.elapsedRealtime()
  if(now<e.readElapsedMs||now-e.readElapsedMs>=750)return "CONTEXT_STALE"
  val m1=e.m1ObservedAtMs ?: return "M1_CONTEXT_UNAVAILABLE"
  if(now<m1||now-m1>=1500)return "M1_CONTEXT_STALE"
  return "ELIGIBLE"
 }
 /**
  * P3 gate input: is this exact capture/owner pair the one the transport is
  * currently bound to? Deliberately the same conditions [eligible] enforces,
  * exposed read-only so `LargeCardRuntime` can refuse **before** reading pixels
  * instead of finding out at `observeLarge()` time.
  */
 fun largeCardSession(token:VisualCaptureToken,captured:SourceToken?):Boolean =
  mode&&capture==token&&owner!=null&&owner==captured&&boundCapture==capture&&boundOwner==owner
 private fun authorityActive(captured:SourceToken?):Boolean =
  captured?.source!="amap_link" || AidlVisualFusionRuntime.snapshot(captured)?.navigationActive==true
 /** AIDL lifecycle boundary: clear only the large-card slot; normal NAV remains AIDL-owned. */
 fun authorityChanged(captured:SourceToken,reason:String,nowMs:Long) {
  // Large route payloads are decoded asynchronously: their original receipt clock can predate
  // an in-flight card. Use the actual boundary handling time for withdrawal so the sender does
  // not reject it as older than that card's transfer start.
  if(mode&&owner==captured){
   val handledAt=SystemClock.elapsedRealtime()
   LargeCardRuntime.aidlBoundary(reason,handledAt)
   AidlVisualCardOnly.withdraw(transport,nowMs,handledAt)
  }
 }
 fun enable(){val binding=MobileEv1Evidence.shared.binding
  check(mode&&capture!=null&&owner!=null&&owner==MobileEv1Evidence.shared.owner()&&MobileVisualRuntime.fence.current==capture&&
   (productMode || (MobileEv1Runtime.session.phase=="ACTIVE"&&capture==binding?.capture&&owner==binding?.token))){"owner/capture未就绪"}
  boundCapture=capture;boundOwner=owner;MobileVisualRuntime.publishing.disable("M2C_EXCLUSIVE");transport.enable()
 }
 fun disable(reason:String){transport.disable(reason);boundCapture=null;boundOwner=null;latest=null;frameObservation=null}
 fun stop(token:VisualCaptureToken,reason:String){if(token==capture){disable(reason);capture=null;owner=null;mode=false;productMode=false}}
 /** Capture safety boundary only; never changes navigation ownership or transport policy. */
 fun invalidateCapture(token:VisualCaptureToken,reason:String){if(token==capture){
  latest=null;frameObservation=null;transport.invalidate(reason)
 }}
 fun frame(token:VisualCaptureToken,p:VisualObservation,result:BitmapExtraction?){
  if(owner?.source=="amap_link"){cardOnlyFrame(token,p);return}
  if(!mode||token!=capture||p.context.owner!=owner||MobileVisualRuntime.fence.current!=token)return
  frameObservation=FrameEvidence(token,owner,p.frame.producerElapsedMs,p.turn!=VisualTurn.UNAVAILABLE,p.reason)
  if(productMode && transport.connected && !transport.enabled && owner==MobileEv1Evidence.shared.owner())enable()
  latest=if(p.turn==VisualTurn.UNAVAILABLE)null else result
  if(p.turn==VisualTurn.UNAVAILABLE){transport.invalidate(if(p.reason=="M1_CONTEXT_STALE" && timingOnlyGap())"CONTEXT_REFRESH_PENDING" else p.reason);return}
  val producer=p.frame.producerElapsedMs ?: run {transport.invalidate("FRAME_CLOCK_UNAVAILABLE");return}
  transport.observe(latest?.asset,producer,p.frame.rawTimestampNs)
 }
 fun cardOnlyFrame(token:VisualCaptureToken,p:VisualObservation){
  if(!mode||token!=capture||p.context.owner!=owner||MobileVisualRuntime.fence.current!=token)return
  frameObservation=FrameEvidence(token,owner,p.frame.producerElapsedMs,p.turn!=VisualTurn.UNAVAILABLE,p.reason)
  if(productMode&&transport.connected&&!transport.enabled&&owner==MobileEv1Evidence.shared.owner())enable()
  latest=null
  if(p.turn==VisualTurn.UNAVAILABLE)transport.observeLarge(null,SystemClock.elapsedRealtime())
 }
 fun diagnostics()="M2c 位图：${latest?.reason ?: "无可用资产"}／${latest?.asset?.size ?: 64}px／2-bit\n"+
  "资产：${latest?.asset?.hash?.take(16) ?: "--"}／${latest?.asset?.bytes?.size ?: 0}B\n"+
  "传输：${transport.status}／MTU ${transport.mtu}／累计${transport.bytesWritten}B、${transport.chunksWritten}数据片\n"+
  "位图实验发布：${if(transport.enabled)"开启（本次代次）" else "关闭"}／1500ms板端租期"
  private val CARD_LOG_EVENTS=setOf(
    "LARGE_KEEP","LARGE_CLEAR_REQUESTED","LARGE_ABORT","LARGE_COMMITTED",
    "LARGE_DEFINE","LARGE_FAILED","LARGE_REJECTED","LARGE_RETRY",
    "LARGE_TIMEOUT","LARGE_TIMEOUT_RETRY","LARGE_PROBE_ACK","LARGE_PROBE_TIMEOUT",
    "LARGE_GUIDANCE_UNSUPPORTED_MTU","LARGE_CAPABILITY_DOWNGRADED",
    // The dedup reference going away is the one event that explains why a card
    // the panel has dropped can be sent again; without it a re-send of the same
    // hash looks like a duplicate.
    "LARGE_RESIDENT_REFERENCE_INVALIDATED",
    // One line per asset transaction outcome, so a session explains itself in
    // logcat without the JSONL pull (the JSONL stays the record of truth).
    "ASSET_ATTEMPT_TERMINAL")
}
