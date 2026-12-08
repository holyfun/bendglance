package dev.motonav.bridge
import java.util.UUID
import org.json.JSONObject

// v2 capability, learned once per connection from a 1x1 probe.
internal const val CAP_UNKNOWN=0
internal const val CAP_SUPPORTED=1
internal const val CAP_UNSUPPORTED=2

/** 当前连接与视觉会话内的协议回包；[connectionEpoch]/[sessionId] 只用于归属校验。 */
data class DeviceLinkAck(val connectionEpoch:Long,val sessionId:Long,val elapsedMs:Long,val status:Int)
/** 当前连接与视觉会话内已知的资产提交失败（NACK／传输超时／写入失败）。 */
data class DeviceLinkFailure(val connectionEpoch:Long,val sessionId:Long,val reason:String)

/** Main-thread asset endpoint; application queue only, never queues multiple GATT writes. */
class VisualAssetSender(private val now:()->Long,private val eligible:()->Boolean,private val event:(JSONObject)->Unit):BleAuxiliary {
 override val writeUuid:UUID=UUID.fromString("6e400004-b5a3-f393-e0a9-e50e24dcca9e")
 override val notifyUuid:UUID=UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
 /** True only for a cached-context timing gap with unchanged valid ownership and UI evidence. */
 var contextTimingGap:()->Boolean={false}
 var forceMtu23=false
 var mobileSelected=false
 override val preferLowLatencyConnection get()=mobileSelected
 override val requestedMtu get()=if(forceMtu23&&mobileSelected)23 else 247
 var enabled=false;private set
 var connected=false;private set
 var mtu=23;private set
 var status="位图通道未连接";private set
 /** 只读观察值：回包与失败都归属到具体连接代次和视觉会话；仅用于状态展示，不参与任何发送决策。 */
 @Volatile private var connectionEpoch=0L
 @Volatile private var ack:DeviceLinkAck?=null
 @Volatile private var failure:DeviceLinkFailure?=null
 /** 当前连接与当前视觉会话内的协议回包；旧连接、旧会话一律不沿用。 */
 fun currentAck():DeviceLinkAck?=ack?.takeIf{connected&&it.connectionEpoch==connectionEpoch&&it.sessionId==sid}
 fun currentFailure():DeviceLinkFailure?=failure?.takeIf{connected&&it.connectionEpoch==connectionEpoch&&it.sessionId==sid}
 var bytesWritten=0L;private set
 var chunksWritten=0L;private set
 private var wake:()->Unit={};private var requestNav:()->Unit={}
 private val queue=ArrayDeque<ByteArray>();private val urgent=ArrayDeque<ByteArray>()
 private data class Renewal(val requestId:Long,val requested:Long,val producer:Long,val frame:Long)
 private var pendingRenewal:Renewal?=null
 private val renewals=mutableMapOf<Long,Renewal>()
 private var lastKeepComplete:Long?=null
 private fun keepOrdinal(bytes:ByteArray)=VisualAssetWire.uint(bytes,8,4)
 private fun dropKeeps(reason:String,all:Boolean=false){
  queue.removeAll{it[1].toInt()==VisualAssetWire.KEEP}
  pendingRenewal?.let {r->log("KEEP_DROPPED",JSONObject().put("ordinal",r.requestId).put("requestId",r.requestId).put("sequenceAssigned",false).put("reason",reason)
   .put("requestElapsedMs",r.requested).put("requestAgeMs",now()-r.requested).put("frameIdentity",r.frame))};pendingRenewal=null
  if(all)for((id,r) in renewals.toMap()){renewals.remove(id);log("KEEP_DROPPED",JSONObject().put("ordinal",id).put("wireOrdinal",id).put("requestId",r.requestId).put("reason",reason)
   .put("requestElapsedMs",r.requested).put("requestAgeMs",now()-r.requested).put("frameIdentity",r.frame))}
 }
 private var boundNavSession:String?=null
 private var lastNavKey:String?=null;private var lastNavCompletedAt=Long.MIN_VALUE
 private fun navKey(bytes:ByteArray)=JSONObject(bytes.toString(Charsets.UTF_8)).also{it.remove("seq")}.toString()
 /** Transport test seam: with NAV writes muted the card runs with no product
  *  traffic on the queue. Only the debug driver sets it. */
 @Volatile var muteNavWrites=false
 /** Transport test seam: "drop_chunk" removes one CHUNK from the next card
  *  transaction (receiver answers 11); "drop_ack" ignores its terminal ACK
  *  (receiver committed, sender must retry once and keep SUPPORTED).
  *  Both are consumed once. Only the debug driver sets them. */
 @Volatile var faultInject:String?=null
 override fun shouldTransmitNav(frame:ByteArray,elapsedMs:Long):Boolean {
  if(muteNavWrites)return false
  if(!enabled||pendingOpen)return true
  val duplicate=runCatching{navKey(frame)==lastNavKey}.getOrDefault(false)
  val accept=!duplicate||elapsedMs-lastNavCompletedAt>=1000||elapsedMs<lastNavCompletedAt
  if(!accept)log("NAV_DUPLICATE_COALESCED",JSONObject().put("lastCompletedElapsedMs",lastNavCompletedAt))
  return accept
 }
 override fun canYieldNav(frame:ByteArray):Boolean {
  if(!enabled || !opened || pendingOpen || cardQueue.isEmpty() || cardIsProbe ||
     AidlVisualFusionRuntime.snapshot(AidlVisualFusionRuntime.currentOwner())?.navigationActive!=true)return false
  val session=boundNavSession ?: return false
  return runCatching {
   val next=JSONObject(frame.toString(Charsets.UTF_8))
   next.optString("ctx")=="nav" && next.optString("session")==session
  }.getOrDefault(false)
 }
 private var opened=false;private var beginWritten=false;private var frameIdentity=Long.MIN_VALUE;private var leasedFrame=Long.MIN_VALUE
 // ---- identity ----
 // The allocator and the slot identity are two different things. Every
 // transaction gets a fresh (id, transfer) pair; KEEP/CLEAR address the
 // *resident* id of the slot they mean, never the allocator cursor.
 private var nextAssetId=0;private var nextTransferId=0
 /** v1 maneuver: the id in the active slot, and the id of the in-flight stage. */
 var maneuverResidentId=0;private set
 private var maneuverStageId=0;private var maneuverStageTransfer=0
 /** v2 card: the id in the large slot, and the id of the in-flight stage. */
 private var cardResidentId=0
 private var cardStageId=0;private var cardStageTransfer=0
 // ---- v2 LARGE_GUIDANCE ----
 // One resident slot and one in-flight stage, shared with v1: a maneuver DEFINE
 // takes the stage and the card restarts from chunk 0 with fresh ids.
 private var cap=CAP_UNKNOWN
 private var card:LargeGuidanceAsset?=null
 private var cardDefining:LargeGuidanceAsset?=null
 private var cardQueue=ArrayDeque<ByteArray>()
 private var cardStartedAt=0L;private var cardIsProbe=false;private var cardWriteStartAt=0L
 private var cardParked:LargeGuidanceAsset?=null
 /** Observer only: the attempt record of the in-flight card transaction (at most one). */
 private var cardAttempt:AssetAttempt?=null
 /** Observer only: why the eligibility gate said no. Never consulted for a decision. */
 @Volatile var eligibilityReason:(()->String?)?=null
 /** Observer only: the terminal ACK this transaction got, once the receiver answered. */
 private var cardAckStatus:Int?=null
 private var cardLeasedHash:String?=null
 private var cardKeepAt=0L
 /** Send counter for logs only; it must never gate a protocol retry. */
 private var cardSendCount=0
 /** Genuine capability probe failures in this session: probes that drained
  *  their frames with no terminal ACK. Local supersession (LARGE_CHANGED,
  *  MANEUVER_PREEMPT, a new binding) is not capability evidence and never
  *  consumes this budget, so churn cannot bypass the one-retry allowance. */
 private var probeFailures=0
 /** 10/11/15 retries for the *current* logical structure: 0, then 1. Reset per structure. */
 private var cardFailureRetries=0
 private var mtuRefused=false
 /** Read-only: 0 unknown, 1 supported, 2 unsupported-or-unknown. */
 val v2Capability get()=cap
 /** In-flight (or last started) card stage id; the allocator is not exposed. */
 val cardAssetId get()=cardStageId
 val cardResidentAssetId get()=cardResidentId
 val maneuverAssetId get()=maneuverResidentId
 @Volatile private var sid=0L;private var requestId=0L;private var wireOrdinal=0L;private var pendingOpen=false
 private var reference:VisualBitmapAsset?=null;private var defining:VisualBitmapAsset?=null;private var latest:VisualBitmapAsset?=null
 private var observedAt=Long.MIN_VALUE;private var beginAt=0L;private var waitingAt:Long?=null;private var cooldown=0L
 private fun log(kind:String,extra:JSONObject=JSONObject()){event(extra.put("kind","asset_transfer").put("event",kind).put("visualSession",sid)
  .put("assetId",maneuverStageId).put("transferId",maneuverStageTransfer).put("maneuverResidentId",maneuverResidentId)
  .put("cardResidentId",cardResidentId).put("elapsedRealtimeMs",now()))}
 private fun logCard(kind:String,extra:JSONObject=JSONObject()){event(extra.put("kind","asset_transfer").put("event",kind).put("visualSession",sid)
  .put("assetId",cardStageId).put("transferId",cardStageTransfer).put("maneuverResidentId",maneuverResidentId)
  .put("cardResidentId",cardResidentId).put("elapsedRealtimeMs",now()))}
 private fun allocIds():Pair<Int,Int>?{
  if(nextAssetId>=65535||nextTransferId>=65535){disable("ID_EXHAUSTED");return null}
  nextAssetId++;nextTransferId++;return nextAssetId to nextTransferId
 }
 override fun diagnostic(event:String,values:Map<String,Any>){log(event,JSONObject(values))}
 override fun ready(mtu:Int,wake:()->Unit,requestNav:()->Unit){connectionEpoch++;this.mtu=mtu;this.wake=wake;this.requestNav=requestNav;connected=true;enabled=false;status="位图通道就绪，MTU=$mtu，等待EV1开启";cap=CAP_UNKNOWN;mtuRefused=false;log("READY",JSONObject().put("mtu",mtu))}
 fun enable(){boundNavSession=null;lastKeepComplete=null;check(connected){"H569位图特征/通知尚未就绪"};disable("NEW_BINDING");enabled=true;sid=(UUID.randomUUID().leastSignificantBits and 0xffffffffL).coerceAtLeast(1);requestId=0;wireOrdinal=0;pendingOpen=true;opened=false;cap=CAP_UNKNOWN;mtuRefused=false
  nextAssetId=0;nextTransferId=0;maneuverResidentId=0;maneuverStageId=0;maneuverStageTransfer=0
  card=null;cardDefining=null;cardParked=null;cardQueue.clear();cardLeasedHash=null;cardKeepAt=0L;cardStartedAt=0L
  cardResidentId=0;cardStageId=0;cardStageTransfer=0;cardSendCount=0;probeFailures=0;cardFailureRetries=0
  // Frames queued for the previous session must not leak into this one.
  urgent.clear()
  requestNav();status="等待新的NAV绑定帧";log("ENABLED")}
 fun disable(reason:String){invalidateCard(reason);invalidate(reason);enabled=false;pendingOpen=false;status="位图发布关闭：$reason";log("DISABLED")}
 private fun freshObservation()=observedAt!=Long.MIN_VALUE && now()>=observedAt && now()-observedAt<500
 private fun pause(reason:String){
  // No stale frame can renew. The device's unchanged 1500ms lease is the display bound.
  // Keep committed bytes/identity so a NEW fresh same-hash frame can re-lease after a gap.
  dropKeeps(reason);latest=null;observedAt=Long.MIN_VALUE
  status="Observation paused: $reason";log("OBSERVATION_PAUSED",JSONObject().put("reason",reason))
 }
 fun invalidate(reason:String){
  if(reason=="FRAME_STALE" || reason=="CONTEXT_REFRESH_PENDING"){pause(reason);return}
  dropKeeps(reason,true);queue.clear();waitingAt=null;beginWritten=false
  if(enabled&&!opened&&(pendingOpen||boundNavSession!=null)){pendingOpen=true;requestNav()}
  val clearId=if(maneuverResidentId!=0)maneuverResidentId else maneuverStageId
  if(sid!=0L&&clearId!=0&&(reference!=null||defining!=null)){urgent.add(VisualAssetWire.clear(sid,clearId,0));wake()}
  reference=null;defining=null;latest=null;observedAt=Long.MIN_VALUE;status="位图无效：$reason";log("CLEAR_REQUESTED",JSONObject().put("reason",reason))
 }
 override fun disconnected(reason:String){
  // The in-flight attempt belongs to the epoch that is ending. Close it before
  // the counter moves, or a reconnect would inherit the old transaction's
  // identity and the new epoch could never be told apart.
  dropKeeps(reason,true);lastKeepComplete=null
  terminalize("DISCONNECTED: $reason",AssetAttemptOutcome.DISCONNECTED,terminalEpoch=connectionEpoch)
  connectionEpoch++;queue.clear();urgent.clear();connected=false;enabled=false;pendingOpen=false;reference=null;defining=null;latest=null;waitingAt=null
  card=null;cardDefining=null;cardParked=null;cardQueue.clear();cardLeasedHash=null;cardKeepAt=0L;cardStartedAt=0L;cap=CAP_UNKNOWN
  maneuverResidentId=0;maneuverStageId=0;maneuverStageTransfer=0;cardResidentId=0;cardStageId=0;cardStageTransfer=0
  probeFailures=0;cardFailureRetries=0;mtuRefused=false
  status="位图通道不可用：$reason";log("DISCONNECTED",JSONObject().put("reason",reason))}
 override fun navSent(bytes:ByteArray){
  runCatching {lastNavKey=navKey(bytes);lastNavCompletedAt=now()}
  runCatching {val row=JSONObject(bytes.toString(Charsets.UTF_8));log("NAV_FRAME",JSONObject().put("session",row.opt("session")).put("seq",row.opt("seq")).put("ctx",row.opt("ctx")).put("bytes",bytes.size))}
  if(!connected||!enabled)return
  try{val j=JSONObject(bytes.toString(Charsets.UTF_8));val session=j.getString("session");val idle=j.optString("ctx")=="idle"
   if(idle || boundNavSession?.let {it!=session}==true) {
    // This completed frame already tells us the boundary. Do not request
    // another idle frame while waiting for an actual navigation session.
    pendingOpen=false;opened=false;boundNavSession=null
    val reason=if(idle)"NAVIGATION_EXIT" else "NAV_SESSION_CHANGED"
    // Receiver revokes both slots on a NAV boundary; producer dedup must follow.
    invalidateCard(reason)
    invalidate(reason)
   }
   if(idle)return
   if(boundNavSession==null)pendingOpen=true
   if(!pendingOpen)return
   val seq=j.getLong("seq");queue.addFirst(VisualAssetWire.open(sid,VisualAssetWire.crc(session.toByteArray()),seq))
   boundNavSession=session;pendingOpen=false;wake()
  }catch(e:Exception){disable("NAV_BINDING_FAILED")}
 }

 fun observe(asset:VisualBitmapAsset?,producerElapsedMs:Long=now(),frameIdentity:Long=producerElapsedMs){
  if(!enabled||!connected)return
  if(now()>=producerElapsedMs && now()-producerElapsedMs>=500){pause("FRAME_STALE");return}
  if(!eligible() && contextTimingGap()){pause("CONTEXT_TIMING_GAP");return}
  if(asset==null||!eligible()||now()<producerElapsedMs){if(reference!=null||defining!=null)invalidate("ASSET_UNAVAILABLE");return}
  latest=asset;observedAt=producerElapsedMs;this.frameIdentity=frameIdentity
  if(pendingOpen||now()<cooldown)return
  val old=defining?:reference
  if(old!=null&&VisualAssetIdentity.reusable(old,asset)){if(reference!=null){log("REUSE",JSONObject().put("hash",asset.hash).put("referenceHash",reference!!.hash).put("producerAgeMs",now()-observedAt));keep()}else wake();return}
  // New structure cannot leave the old displayed arrow leased during a slow transfer.
  val opened=queue.firstOrNull()?.takeIf{it[1].toInt()==VisualAssetWire.OPEN}
  // The card yields the single stage at a chunk boundary and restarts from 0
  // afterwards with fresh ids: no resume, because the receiver burned its stage.
  if(cardDefining!=null){val parked=cardDefining;abortCard("MANEUVER_PREEMPT");cardParked=parked}
  if(old!=null)invalidate("ASSET_CHANGED") else queue.clear()
  latest=asset;observedAt=producerElapsedMs;this.frameIdentity=frameIdentity;if(opened!=null)queue.add(opened)
  val ids=allocIds()?:return
  maneuverStageId=ids.first;maneuverStageTransfer=ids.second
  defining=asset;beginAt=0;beginWritten=false;waitingAt=null
  queue.add(VisualAssetWire.begin(sid,maneuverStageTransfer,maneuverStageId,asset,mtu));queue.addAll(VisualAssetWire.chunks(sid,maneuverStageTransfer,asset.bytes,mtu));queue.add(VisualAssetWire.end(sid,maneuverStageTransfer,maneuverStageId))
  status="传输资产 $maneuverStageId：${asset.bytes.size}B";log("DEFINE",JSONObject().put("hash",asset.hash).put("payloadBytes",asset.bytes.size).put("crc32",asset.crc).put("mtu",mtu));wake()
 }
 /**
  * 大卡输入：hash 变化才传输，同 hash 只续租；结构变化时旧传输作废（burned id）。
  *
  * @return true 表示 sender 已经**接管**这张资产：它要么正在传（cardDefining）、
  *   要么排队等 maneuver 让出 stage（cardParked）、要么已经是 resident（card）。
  *   false 表示明确没接管——未连接/未启用、时间早于会话、`mtu<247`、能力已降级、
  *   或 asset 为 null。callback 之后不存在"静默丢弃"：所有拒绝都在这里返回 false，
  *   调用方（`LargeCardProducer`）据此不更新"已发送"，下个稳定帧会重试。
  */
 fun observeLarge(asset:LargeGuidanceAsset?,at:Long=now()):Boolean{
  if(!enabled||!connected)return false
  if(at<cardStartedAt)return false
  if(asset==null){if(card!=null||cardDefining!=null||cardParked!=null)invalidateCard("LARGE_UNAVAILABLE");return false}
  if(cap==CAP_UNSUPPORTED){if(card!=null||cardDefining!=null||cardParked!=null)invalidateCard("LARGE_UNSUPPORTED");return false}
  if(cardDefining!=null&&cardDefining!!.hash==asset.hash)return true
  if(card!=null&&card!!.hash==asset.hash){cardParked=asset;keepLarge();return true}
  if(cardDefining!=null)abortCard("LARGE_CHANGED")
  // A different structure starts a new logical asset: its own retry budget.
  cardFailureRetries=0
  cardParked=asset
  pumpCard(at)
  return owns(asset)
 }
 /** Postcondition of [observeLarge]: does the sender now hold this exact asset? */
 private fun owns(asset:LargeGuidanceAsset):Boolean=
  cardParked?.hash==asset.hash||cardDefining?.hash==asset.hash||(card!=null&&card!!.hash==asset.hash)
 private fun pumpCard(at:Long){
  if(!enabled||!connected||cap==CAP_UNSUPPORTED||cardDefining!=null)return
  if(defining!=null)return                       // 单一 in-flight stage：maneuver 先占
  // Only a real pending card is worth reporting: a bare pumpCard() must not
  // overwrite an unrelated status line.
  if(mtu<247){if(cardParked!=null)refuseMtu();return}
  val target=cardParked?:return
  if(card!=null&&card!!.hash==target.hash)return
  cardParked=null
  startCard(target,probe=cap==CAP_UNKNOWN)
  // While probing, keep the real card parked so a SUPPORTED answer starts it.
  if(cap==CAP_UNKNOWN)cardParked=target
 }
 /** Frozen protocol: negotiated MTU < 247 means the sender emits no v2 wire at all. */
 private fun refuseMtu(){
  cardParked=null
  if(mtuRefused)return
  mtuRefused=true
  status="MTU=$mtu < 247：大卡不发送"
  logCard("LARGE_GUIDANCE_UNSUPPORTED_MTU",JSONObject().put("mtu",mtu))
  // No v2 wire was emitted, so there is no transaction to close. Without this
  // row an MTU23 session is indistinguishable from a session that never had a
  // card, which is exactly the ambiguity the re-test could not resolve.
  AssetAttemptLog.submit(AssetAttempt.refused(connectionEpoch,sid,mtu,"MTU_BELOW_247",now()))
 }
 private fun startCard(asset:LargeGuidanceAsset,probe:Boolean){
  if(mtu<247){refuseMtu();return}
  val ids=allocIds()?:return
  cardStageId=ids.first;cardStageTransfer=ids.second
  cardDefining=asset;cardIsProbe=probe
  cardStartedAt=now();cardSendCount++;cardWriteStartAt=0L
  cardAckStatus=null
  // Observer only. A transaction that replaces one still in flight would
  // otherwise lose a terminal row silently; closing it first keeps the
  // "one terminal record per transaction" invariant true by construction.
  cardAttempt?.let{terminalize("SUPERSEDED_BY_NEW_TRANSACTION",AssetAttemptOutcome.LOCAL_CANCELLED)}
  cardAttempt=AssetAttempt.transaction(connectionEpoch,sid,cardStageId,cardStageTransfer,
   if(probe)null else asset.hash,if(probe)AssetAttempt.TYPE_PROBE else AssetAttempt.TYPE_LARGE,mtu,cardStartedAt)
  // A probe start is not a failed attempt: only the timeout path below may
  // spend the one-retry allowance.
  cardQueue.clear()
  if(probe){
   cardQueue.addAll(VisualAssetWire.probeFrames(sid,cardStageTransfer,cardStageId))
  }else{
   val mtuNow=mtu
   val chunkStride=minOf(VisualAssetWire.stride(mtuNow),asset.bytes.size)
   cardQueue.add(VisualAssetWire.defineV2(sid,cardStageTransfer,cardStageId,asset,mtuNow))
   cardQueue.addAll(VisualAssetWire.chunksWith(sid,cardStageTransfer,asset.bytes,chunkStride))
   cardQueue.add(VisualAssetWire.end(sid,cardStageTransfer,cardStageId))
   if(faultInject=="drop_chunk"&&cardQueue.size>3){
    faultInject=null
    val frames=cardQueue.toMutableList()
    val at=frames.size/2                       // a CHUNK, never DEFINE or END
    frames.removeAt(at)
    cardQueue.clear();cardQueue.addAll(frames)
    logCard("FAULT_CHUNK_DROPPED",JSONObject().put("frames",frames.size).put("droppedAt",at))
   }
  }
  status=if(probe)"探测 v2 能力（1x1）" else "传输大卡 $cardStageId：${asset.bytes.size}B"
  logCard(if(probe)"LARGE_PROBE_SENT" else "LARGE_DEFINE",JSONObject()
   // hash is log-only: it lets the P3 producer match its own offer to this
   // transaction. No wire field changed.
   .put("hash",if(probe)"PROBE" else asset.hash)
   .put("bytes",if(probe)VisualAssetWire.PROBE_PAYLOAD.size else asset.bytes.size)
   .put("w",if(probe)1 else asset.width).put("h",if(probe)1 else asset.height)
   .put("mtu",mtu).put("sends",cardSendCount).put("retries",cardFailureRetries))
  wake()
 }
 private fun abortCard(reason:String,outcome:AssetAttemptOutcome=outcomeFor(reason),
                       ackStatus:Int?=cardAckStatus,ackObserved:Boolean=cardAckStatus!=null){
  terminalize(reason,outcome,ackStatus,ackObserved)
  cardQueue.clear();cardDefining=null;cardStartedAt=0L;cardIsProbe=false;cardWriteStartAt=0L
  logCard("LARGE_ABORT",JSONObject().put("reason",reason))
 }
 /**
  * Observer-only terminal step: closes the attempt record, if any, and nothing else.
  *
  * The record is taken away before it is written, so every later path — a late
  * ACK, a duplicate callback, a disconnect after a timeout, a preemption followed
  * by a late write completion — finds nothing to close and cannot produce a second
  * terminal row. No transport decision reads the result.
  */
 private fun terminalize(reason:String,outcome:AssetAttemptOutcome,ackStatus:Int?=null,
                         ackObserved:Boolean=false,terminalEpoch:Long=connectionEpoch){
  val attempt=cardAttempt?:return
  cardAttempt=null
  val at=now()
  val row=attempt.terminalize(outcome,reason,at,ackStatus,ackObserved,terminalEpoch,
   eligibilityReason=if(outcome==AssetAttemptOutcome.ELIGIBILITY_FAILED)eligibilityReasonCode() else null,
   preemptionReason=if(outcome==AssetAttemptOutcome.PREEMPTED)reason else null)
  if(row!=null)AssetAttemptLog.submit(row)
  logCard("ASSET_ATTEMPT_TERMINAL",JSONObject().put("outcome",outcome.name).put("failureClass",outcome.failureClass)
   .put("reason",reason).put("ackObserved",ackObserved).put("ackStatus",ackStatus ?: JSONObject.NULL))
 }
 /** Read-only, best effort: the attempt log must never fail a transaction. */
 private fun eligibilityReasonCode():String?=runCatching{eligibilityReason?.invoke()}.getOrNull()
 /**
  * The sender's existing terminal reasons, mapped onto the frozen outcome
  * vocabulary shared with SIM-RIDE. This is a lookup, not a second state machine:
  * every value below is produced by a branch that already existed.
  */
 internal fun outcomeFor(reason:String):AssetAttemptOutcome=when{
  reason=="PROBE_DONE"->AssetAttemptOutcome.COMMITTED
  reason=="ELIGIBILITY_FAILED"||reason=="LARGE_UNAVAILABLE"->AssetAttemptOutcome.ELIGIBILITY_FAILED
  reason=="MANEUVER_PREEMPT"||reason=="LARGE_CHANGED"->AssetAttemptOutcome.PREEMPTED
  reason.startsWith("LARGE_TIMEOUT")||reason.startsWith("PROBE_TIMEOUT")->AssetAttemptOutcome.TIMEOUT
  reason.startsWith("LARGE_NACK_")||reason.startsWith("LARGE_REJECT_")||
   reason.startsWith("LARGE_RETRY_")||reason.startsWith("LARGE_UNSUPPORTED_")->AssetAttemptOutcome.ACK_REJECTED
  else->AssetAttemptOutcome.LOCAL_CANCELLED
 }
 private fun invalidateCard(reason:String){
  if(card!=null||cardDefining!=null||cardParked!=null||cardQueue.isNotEmpty()){
   abortCard(reason)
   // CLEAR only ever addresses a slot that committed. An uncommitted stage id
   // was never accepted by the receiver, so clearing it would just earn a
   // status 12 for an id the device has never held.
   if(cardResidentId!=0){
    urgent.add(VisualAssetWire.clear(sid,cardResidentId,0))
    logCard("LARGE_CLEAR_REQUESTED",JSONObject().put("reason",reason))
    cardResidentId=0
   }else{
    // The producer already remembers the accepted offer even if it never reached the panel.
    logCard("LARGE_OFFER_WITHDRAWN",JSONObject().put("reason",reason))
   }
  }
  card=null;cardParked=null;cardLeasedHash=null;cardKeepAt=0L;wake()
 }
 private fun keepLarge(){
  if(!enabled||!connected||card==null||cardResidentId==0)return
  if(cardLeasedHash!=card!!.hash)return
  // Keep the bounded receiver lease overlapping between capture frames. CLEAR
  // remains immediate, so this cannot outlive an authoritative no-card state.
  if(now()-cardKeepAt<500)return
  cardKeepAt=now()
  urgent.add(VisualAssetWire.keep(sid,cardResidentId,0))
  logCard("LARGE_KEEP")
  wake()
 }
 /**
  * Debug only: refresh the resident card's lease without a new source frame.
  *
  * A junction card lives on the phone for a few seconds, so the panel drops it
  * long before anyone can photograph it. Re-issuing KEEP for the card already
  * sitting in the resident slot holds the same pixels without re-sending bytes.
  * Returns false when there is nothing resident to hold.
  */
 fun holdResidentCard(expectedVisualSession:Long?=null,expectedResidentId:Int?=null):Boolean{
  if(!enabled||!connected||card==null||cardResidentId==0)return false
  if(expectedVisualSession!=null&&expectedVisualSession!=sid)return false
  if(expectedResidentId!=null&&expectedResidentId!=cardResidentId)return false
  if(cardLeasedHash!=card!!.hash)return false
  keepLarge();return true
 }
 private fun onCardAck(statusCode:Int){
  val target=cardDefining?:return
  // From here on every branch is terminal for this transaction (or its retry),
  // and each one was driven by an ACK the receiver actually sent.
  cardAckStatus=statusCode
  val elapsed=if(cardStartedAt>0)now()-cardStartedAt else 0L
  val fromDefine=if(cardWriteStartAt>0)now()-cardWriteStartAt else 0L
  // The terminal ACK artefact the device test reads: arrival + DEFINE→commit.
  logCard("ACK",JSONObject().put("status",statusCode).put("active",false).put("large",true)
   .put("probe",cardIsProbe).put("transferMs",elapsed).put("defineToCommitMs",fromDefine)
   .put("sends",cardSendCount).put("retries",cardFailureRetries))
  if(cardIsProbe){
   // DEFINE_V2 success is silent: only the END's terminal ACK is evidence.
   // 10/15 are v2-only statuses, so they still prove a v2 receiver.
   // 11 on a legal 1x1 is the v1 END answer; 12/13/14 are explicit rejects.
   val supported=statusCode==1||statusCode==10||statusCode==15
   cap=if(supported)CAP_SUPPORTED else CAP_UNSUPPORTED
   logCard("LARGE_PROBE_ACK",JSONObject().put("status",statusCode).put("capability",cap).put("probeFailures",probeFailures))
   abortCard("PROBE_DONE",if(supported)AssetAttemptOutcome.COMMITTED else AssetAttemptOutcome.ACK_REJECTED,
    statusCode,true)
   if(cap==CAP_SUPPORTED)pumpCard(now())
   return
  }
  when(statusCode){
   1->{
    terminalize("LARGE_COMMITTED",AssetAttemptOutcome.COMMITTED,statusCode,true)
    card=target;cardLeasedHash=target.hash;cardDefining=null;cardStartedAt=0L
    cardResidentId=cardStageId;cardFailureRetries=0
    status="大卡已提交 $cardResidentId（${target.bytes.size}B）"
    logCard("LARGE_COMMITTED",JSONObject().put("hash",target.hash).put("bytes",target.bytes.size)
     // Absolute elapsedRealtime of the first card frame that reached the wire.
     // Log-only, and the only way a later stage can measure
     // "sender accepted -> transport started" without arithmetic on durations.
     .put("writeStartElapsedRealtimeMs",cardWriteStartAt)
     .put("transferMs",elapsed).put("defineToCommitMs",fromDefine))
    pumpCard(now())
   }
   // v2-supported but this transaction failed: one full retransmit per logical
   // structure, never a resume, and the retry budget is not the send counter.
   10,11,15->{
    if(cardFailureRetries<1){
     cardFailureRetries++
     logCard("LARGE_RETRY",JSONObject().put("status",statusCode).put("retries",cardFailureRetries))
     abortCard("LARGE_RETRY_$statusCode");cardParked=target;pumpCard(now())
    }else{
     failure=DeviceLinkFailure(connectionEpoch,sid,"LARGE_NACK_$statusCode")
     logCard("LARGE_FAILED",JSONObject().put("status",statusCode).put("reason","RETRY_EXHAUSTED"))
     abortCard("LARGE_NACK_$statusCode")
    }
   }
   // 12 is the receiver refusing *this* asset (field/payload), not a verdict on
   // v2: no retry, and the capability stays SUPPORTED.
   12->{
    failure=DeviceLinkFailure(connectionEpoch,sid,"LARGE_REJECT_$statusCode")
    logCard("LARGE_REJECTED",JSONObject().put("status",statusCode).put("capability",cap))
    abortCard("LARGE_REJECT_$statusCode")
   }
   // 13 MTU / 14 unsupported are the receiver saying it cannot hold a v2 large
   // card at all. A probe that already committed does not override that -- a
   // renegotiated MTU or a different receiver can produce it mid-session -- so
   // the capability drops to unsupported-or-unknown. No retry: the next attempt
   // would fail identically.
   else->{
    cap=CAP_UNSUPPORTED
    failure=DeviceLinkFailure(connectionEpoch,sid,"LARGE_UNSUPPORTED_$statusCode")
    status="H569 不接受 v2 大卡（status=$statusCode）"
    logCard("LARGE_CAPABILITY_DOWNGRADED",JSONObject().put("status",statusCode).put("capability",cap))
    invalidateCard("LARGE_UNSUPPORTED_$statusCode")
   }
  }
 }
 private fun keep(){
  if(!enabled||reference==null||latest==null||maneuverResidentId==0)return
  if(now()-observedAt>=500||now()<observedAt||!eligible()||leasedFrame==frameIdentity)return
  leasedFrame=frameIdentity
  val id=++requestId
  log("KEEP_REQUESTED",JSONObject().put("ordinal",id).put("requestId",id).put("sequenceAssigned",false).put("frameIdentity",frameIdentity).put("producerAgeMs",now()-observedAt)
   .put("assetId",maneuverResidentId).put("keepTarget","maneuver"))
  dropKeeps("SUPERSEDED_BY_FRESH_FRAME")
  pendingRenewal=Renewal(id,now(),observedAt,frameIdentity)
  queue.add(VisualAssetWire.keep(sid,maneuverResidentId,0));wake()
 }
 // KEEP and CLEAR share one receiver sequence. Queued frames hold a zero placeholder;
 // wire ordinals are assigned only after scheduler priority has selected a frame.
 private fun dispatch(frame:ByteArray, maneuverRenewal:Boolean=false):ByteArray? {
  val op=frame.getOrNull(1)?.toInt()
  if(op!=VisualAssetWire.KEEP && op!=VisualAssetWire.CLEAR)return frame
  if(wireOrdinal>=0xffffffffL){disable("ORDINAL_EXHAUSTED");urgent.clear();return null}
  val assigned=++wireOrdinal
  val renewal=if(maneuverRenewal)pendingRenewal.also {pendingRenewal=null} else null
  for(i in 0..3)frame[8+i]=((assigned ushr (8*i)) and 255).toByte()
  if(renewal!=null)renewals[assigned]=renewal
  return frame
 }
 override fun next(urgentOnly:Boolean):ByteArray?=next(urgentOnly,true)
 override fun next(urgentOnly:Boolean,allowRenewal:Boolean):ByteArray?{
  if(!connected)return null
  urgent.removeFirstOrNull()?.let{return dispatch(it)}
  if(enabled&&defining!=null&&beginWritten&&now()-beginAt>=10000){failure=DeviceLinkFailure(connectionEpoch,sid,"TRANSFER_TIMEOUT");invalidate("TRANSFER_TIMEOUT");cooldown=now()+2000;return urgent.removeFirstOrNull()?.let {dispatch(it)}}
  if(!enabled)return null
  if(!eligible()){
   if(contextTimingGap()){pause("CONTEXT_TIMING_GAP");return urgent.removeFirstOrNull()?.let {dispatch(it)}}
   val maneuverInvalid=reference!=null||defining!=null
   if(maneuverInvalid)invalidate("ELIGIBILITY_FAILED")
   if(card!=null||cardDefining!=null||cardParked!=null)invalidateCard("ELIGIBILITY_FAILED")
   // Preserve maneuver's urgent clear; card-only invalidation wakes a later pump.
   return if(maneuverInvalid)urgent.removeFirstOrNull()?.let {dispatch(it)} else null
  }
  if(pendingOpen)return null
  val fresh=freshObservation()
  if(!fresh)dropKeeps("FRAME_STALE")
  if(fresh && reference!=null && (allowRenewal || !urgentOnly))queue.firstOrNull {it[1].toInt()==VisualAssetWire.KEEP}?.let {queue.remove(it)
   pendingRenewal?.let {r->log("KEEP_SELECTED",JSONObject().put("ordinal",r.requestId).put("requestId",r.requestId).put("sequenceAssigned",false)
    .put("queueMs",now()-r.requested).put("producerAgeMs",now()-observedAt).put("frameIdentity",r.frame))}
   return dispatch(it,true)}
  if(urgentOnly)return null
  // A parked card restarts as soon as the maneuver stage is free again.
  if(cardParked!=null&&cardDefining==null&&defining==null)pumpCard(now())
  // A card that drained its queue without a terminal ACK is a transmission
  // failure, not a capability verdict: retry once and keep SUPPORTED.
  if(cardDefining!=null&&cardQueue.isEmpty()&&cardStartedAt>0&&now()-cardStartedAt>=4000){
   val stuck=cardDefining
   if(cardIsProbe){
    // Only a probe that reached the timeout without its terminal ACK is
    // capability evidence; that, and only that, spends the allowance.
    probeFailures++
    if(probeFailures<2&&stuck!=null){
     logCard("LARGE_PROBE_TIMEOUT_RETRY",JSONObject().put("failures",probeFailures))
     abortCard("PROBE_TIMEOUT");startCard(stuck,true)
    }
    else{cap=CAP_UNSUPPORTED;abortCard("PROBE_TIMEOUT");logCard("LARGE_PROBE_TIMEOUT",JSONObject().put("failures",probeFailures))}
   }else if(cardFailureRetries<1&&stuck!=null){
    cardFailureRetries++
    logCard("LARGE_TIMEOUT_RETRY",JSONObject().put("retries",cardFailureRetries))
    abortCard("LARGE_TIMEOUT_RETRY");cardParked=stuck;pumpCard(now())
   }else{
    failure=DeviceLinkFailure(connectionEpoch,sid,"LARGE_TIMEOUT")
    logCard("LARGE_FAILED",JSONObject().put("reason","NO_TERMINAL_ACK").put("retries",cardFailureRetries))
    abortCard("LARGE_TIMEOUT")
   }
   return urgent.removeFirstOrNull()?.let {dispatch(it)}
  }
  val first=queue.firstOrNull()
  if(first!=null && (fresh || first[1].toInt()==VisualAssetWire.OPEN)){
   val maneuver=queue.removeFirst()
   if(maneuver[1].toInt()==VisualAssetWire.BEGIN){beginAt=now();beginWritten=true;log("BEGIN_SENT",JSONObject().put("producerAgeMs",now()-observedAt))}
   return dispatch(maneuver,maneuver[1].toInt()==VisualAssetWire.KEEP)
  }
  // Card chunks only run when no maneuver frame is ready: maneuver always wins.
  return cardQueue.removeFirstOrNull()?.also{
   if(cardDefining!=null){
    if(cardWriteStartAt==0L)cardWriteStartAt=now()
    // Counted when the frame leaves the queue, not when its callback returns:
    // a link that dies mid-transaction must still report how far it got.
    cardAttempt?.onFrame(it[1].toInt(),it.size,now())
    logCard("LARGE_WRITE_START",JSONObject().put("opcode",it[1].toInt()).put("bytes",it.size)
     .put("probe",cardIsProbe).put("sinceDefineMs",if(cardWriteStartAt>0)now()-cardWriteStartAt else 0L))
   }
  }
 }
 override fun beforeWrite(bytes:ByteArray):Boolean {
  if(bytes.getOrNull(1)?.toInt()!=VisualAssetWire.KEEP)return true
  val id=keepOrdinal(bytes)
  val target=VisualAssetWire.uint(bytes,6,2)
  // Card keeps use their own resident slot, independently of maneuver frame freshness.
  if(cardResidentId!=0 && target==cardResidentId.toLong())
   return enabled && connected && VisualAssetWire.uint(bytes,2,4)==sid && card!=null
  val valid=enabled && connected && VisualAssetWire.uint(bytes,2,4)==sid && reference!=null &&
   VisualAssetWire.uint(bytes,6,2)==maneuverResidentId.toLong() && renewals.containsKey(id) && freshObservation() && eligible()
  if(!valid)renewals.remove(id)?.let {r->log("KEEP_DROPPED",JSONObject().put("ordinal",id).put("wireOrdinal",id).put("requestId",r.requestId)
   .put("reason","PRE_SEND_INVALID").put("requestAgeMs",now()-r.requested))}
  return valid
 }
 override fun writeResult(bytes:ByteArray,success:Boolean){
  bytesWritten+=if(success)bytes.size else 0
  if(bytes.size<6||VisualAssetWire.uint(bytes,2,4)!=sid)return
  if(!success){terminalize("WRITE_FAILED",AssetAttemptOutcome.PROTOCOL_ERROR);dropKeeps("WRITE_FAILED",true);failure=DeviceLinkFailure(connectionEpoch,sid,"WRITE_FAILED");queue.clear();urgent.clear();enabled=false;status="资产写入失败；NAV继续";log("WRITE_FAILED");return}
  if(bytes[1].toInt()==VisualAssetWire.KEEP){
   val id=keepOrdinal(bytes)
   renewals.remove(id)?.let {r->log("KEEP_COMPLETED",JSONObject().put("ordinal",id).put("wireOrdinal",id).put("requestId",r.requestId).put("requestElapsedMs",r.requested)
    .put("requestToCompleteMs",now()-r.requested).put("completionGapMs",lastKeepComplete?.let {now()-it} ?: JSONObject.NULL)
    .put("producerAgeMs",now()-r.producer).put("frameIdentity",r.frame))}
   lastKeepComplete=now()
  }
  if(bytes[1].toInt()==VisualAssetWire.CHUNK)chunksWritten++
  if(bytes[1].toInt()==VisualAssetWire.OPEN)opened=true
  if(bytes[1].toInt()==VisualAssetWire.END&&defining!=null&&VisualAssetWire.uint(bytes,6,2)==maneuverStageTransfer.toLong()&&VisualAssetWire.uint(bytes,8,2)==maneuverStageId.toLong())waitingAt=now()
  // Per-packet completion timestamps for the card: DEFINE → chunks → END.
  if(cardDefining!=null&&VisualAssetWire.uint(bytes,6,2)==cardStageTransfer.toLong())
   logCard("LARGE_WRITE",JSONObject().put("opcode",bytes[1].toInt()).put("bytes",bytes.size)
    .put("probe",cardIsProbe))
  log("WRITE",JSONObject().put("opcode",bytes[1].toInt()).put("bytes",bytes.size).put("producerAgeMs",if(observedAt==Long.MIN_VALUE)JSONObject.NULL else now()-observedAt))
 }
 override fun notification(bytes:ByteArray){
  if(bytes.size!=12||bytes[0].toInt() and 255!=0xc2||bytes[1].toInt()!=7||!enabled||VisualAssetWire.uint(bytes,2,4)!=sid)return
  val ackId=VisualAssetWire.uint(bytes,8,2)
  val statusCode=bytes[10].toInt() and 255
  // Card ACKs belong to the card stage; a KEEP ACK carries the resident id.
  if(cardDefining!=null&&ackId==cardStageId.toLong()){
   if(faultInject=="drop_ack"&&statusCode==1){faultInject=null;logCard("FAULT_ACK_DROPPED",JSONObject().put("status",statusCode));return}
   onCardAck(statusCode);return
  }
  if(ackId!=maneuverStageId.toLong()&&ackId!=maneuverResidentId.toLong())return
  ack=DeviceLinkAck(connectionEpoch,sid,now(),statusCode)
  if(statusCode>=10)failure=DeviceLinkFailure(connectionEpoch,sid,"FINAL_NACK_$statusCode")
  log("ACK",JSONObject().put("status",statusCode).put("active",bytes[11].toInt()!=0).put("transferMs",now()-beginAt))
  if(statusCode==1 && VisualAssetWire.uint(bytes,6,2)==maneuverStageTransfer.toLong() && defining!=null){failure=null;reference=defining;defining=null;waitingAt=null;beginWritten=false;maneuverResidentId=maneuverStageId;status="CRC提交成功；等待/发送续租";keep();pumpCard(now())}
  else if(statusCode==2&&reference!=null){failure=null;status="H569资产已激活 $maneuverResidentId"}
  else if(statusCode>=10&&defining!=null&&VisualAssetWire.uint(bytes,6,2)==maneuverStageTransfer.toLong()){invalidate("FINAL_NACK_$statusCode");cooldown=now()+2000;pumpCard(now())}
 }
}
