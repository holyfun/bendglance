package dev.motonav.bridge

/** Cached eligibility only; never accesses Android windows on the normalized/transport path. */
object MobileTrafficLightEligibility {
    fun allows(inputs:VisualTurnInputs?,owner:SourceToken,nowMs:Long,producerMs:Long?=null,currentFrame:Boolean=false):Boolean {
        val e=inputs?.eligibility ?: return false
        if(!(if(currentFrame)e.trafficFrameEligible ?: e.trafficEligible ?: e.eligible else e.trafficEligible ?: e.eligible) || e.owner!=owner || e.m1Owner!=owner || e.capture!=inputs.currentCapture || inputs.captureOwner!=owner)return false
        if(nowMs<e.readElapsedMs || nowMs-e.readElapsedMs>=750)return false
        val observed=e.m1ObservedAtMs ?: return false
        if(nowMs<observed || nowMs-observed>=1500)return false
        return producerMs==null || producerMs>=(e.trafficMinFrameElapsedMs ?: e.minFrameElapsedMs)
    }
}

/** 显示立即失效，短期身份/数字校验记忆独立保留。全部使用producer monotonic时间。 */
class MobileTrafficLightState {
    companion object {const val LEASE_MS=1800L}
    private var owner:SourceToken?=null;private var capture:VisualCaptureToken?=null
    private var producer=Long.MIN_VALUE;private var phase:String?=null;private var deadline:Long?=null
    private var displayProducer=Long.MIN_VALUE
    private var graceUntil:Long?=null
    private val tracker=TrafficLightTrack()
    private data class Reading(val trackId:Long,val phase:String,val deadline:Long,val producerMs:Long,val agreements:Int=1)
    private data class PhaseReading(val trackId:Long,val phase:String,val producerMs:Long)
    private var phaseReference:PhaseReading?=null;private var phasePending:PhaseReading?=null
    private var reference:Reading?=null;private var pending:Reading?=null
    var lastReason="NO_TRAFFIC_OBSERVATION";private set
    val track get()=tracker.snapshot
    private val listeners=mutableSetOf<()->Unit>()
    fun select(owner:SourceToken,capture:VisualCaptureToken,producerMs:Long,nowMs:Long,visual:TrafficVisual,
        currentOwner:SourceToken?,currentCapture:VisualCaptureToken?):TrackedTrafficLight? {
        if(owner!=currentOwner||capture!=currentCapture)return null
        if(this.owner!=owner||this.capture!=capture){clear();this.owner=owner;this.capture=capture;producer=Long.MIN_VALUE}
        if(nowMs<producerMs||nowMs-producerMs>=500||producerMs<=producer)return null
        return tracker.select(visual,producerMs)
    }
    fun observe(owner:SourceToken,capture:VisualCaptureToken,producerMs:Long,nowMs:Long,visual:TrafficVisual,
        currentOwner:SourceToken?,currentCapture:VisualCaptureToken?,selected:TrackedTrafficLight?=null):Boolean {
        if(owner!=currentOwner || capture!=currentCapture)return false
        val chosen=selected ?: select(owner,capture,producerMs,nowMs,visual,currentOwner,currentCapture)
        if(chosen==null || this.owner!=owner||this.capture!=capture||chosen.producerMs!=producerMs||
            nowMs<producerMs||nowMs-producerMs>=500) {
            if(nowMs<producerMs||nowMs-producerMs>=500)return clear(owner,capture)
            return false
        }
        if(producerMs<=producer)return false
        producer=producerMs
        val candidate=chosen.visual;val id=chosen.trackId
        if(id==null||candidate.phase !in setOf("RED","GREEN")||candidate.primary==null||candidate.marker==null) {
            lastReason=if(chosen.reason.startsWith("TRACK_"))chosen.reason else candidate.reason
            pending=null;phasePending=null
            if(chosen.graceEligible && phase!=null) {
                if(graceUntil==null)graceUntil=minOf(nowMs+1000,displayProducer+LEASE_MS)
                if(nowMs<graceUntil!!) {lastReason="TRACK_REACQUIRE_GRACE";return false}
            }
            return clearDisplay()
        }
        displayProducer=producerMs;graceUntil=null
        // 新鲜且有资格的颜色改变即切断旧相位数字基准；不能在往返换相位后复活。
        if(reference?.trackId!=id||reference?.phase!=candidate.phase.lowercase())reference=null
        if(pending?.trackId!=id)pending=null
        val color=candidate.phase.lowercase();val seconds=candidate.seconds?.takeIf {it>=0}
        val next=seconds?.let {Reading(id,color,producerMs+it.toLong()*1000,producerMs)}
        val ref=reference?.takeIf {producerMs>=it.producerMs && producerMs-it.producerMs<TrafficLightTrack.MEMORY_MS}
        val expectedAgreement=next!=null && ref?.phase==color && kotlin.math.abs(next.deadline-ref.deadline)<=2000
        val phaseChanged=phaseReference?.let {it.trackId==id&&it.phase!=color}==true
        val waiting=pending
        val consecutiveAgreement=next!=null&&waiting!=null&&waiting.trackId==id&&waiting.phase==color&&
            producerMs-waiting.producerMs in 200..1200 && kotlin.math.abs(next.deadline-waiting.deadline)<=1500
        val tooClose=next!=null&&waiting!=null&&waiting.trackId==id&&waiting.phase==color&&
            producerMs-waiting.producerMs in 0..199 && kotlin.math.abs(next.deadline-waiting.deadline)<=1500
        val evidence=next?.copy(agreements=if(consecutiveAgreement)waiting!!.agreements+1 else 1)
        val required=if(ref?.phase==color)3 else 2
        val acceptedNumber=next!=null&&(expectedAgreement||(evidence!!.agreements>=required))
        // 无数字的绿相位也只使用当前观测；新灯须有独立帧确认，不继承旧倒计时。
        val phaseRef=phaseReference?.takeIf {it.trackId==id&&it.phase==color&&producerMs-it.producerMs in 0 until TrafficLightTrack.MEMORY_MS}
        val phaseWait=phasePending
        val phaseAgreement=phaseWait!=null&&phaseWait.trackId==id&&phaseWait.phase==color&&producerMs-phaseWait.producerMs in 200..1200
        if(next==null&&color=="green"&&phaseRef==null&&ref?.phase!=color&&!phaseAgreement) {
            if(phaseWait==null||phaseWait.trackId!=id||phaseWait.phase!=color||producerMs-phaseWait.producerMs>=1200)
                phasePending=PhaseReading(id,color,producerMs)
            pending=null;lastReason="GREEN_PHASE_PENDING"
            return clearDisplay()
        }
        phaseReference=PhaseReading(id,color,producerMs);phasePending=null
        val oldPhase=phase;val oldDeadline=deadline
        phase=color
        // 同track/phase的量化误差只续资格，不反复移动已验证到期时间。
        // 显著变化仍先撤数字、连续确认后校准；未知/消失仍立即撤显示。
        val predicted=ref?.deadline?.takeIf {it>=producerMs}?.let {(it-producerMs+999)/1000}
        val quantizationAgreement=expectedAgreement&&predicted!=null&&kotlin.math.abs(seconds-predicted)<=1
        deadline=if(acceptedNumber) {if(quantizationAgreement)ref!!.deadline else next!!.deadline} else null
        if(acceptedNumber){reference=next!!.copy(deadline=deadline!!);tracker.confirmedReading(id,color,deadline!!);pending=null;lastReason=if(phaseChanged)"TRACK_PHASE_CHANGE" else "COUNTDOWN_ACCEPTED"}
        else {pending=if(tooClose)waiting else evidence;lastReason=if(next==null)"COUNTDOWN_UNKNOWN" else if(ref?.phase==color)"COUNTDOWN_JUMP_PENDING" else "COUNTDOWN_INITIAL_PENDING"}
        val changed=oldPhase!=phase || (oldDeadline==null)!=(deadline==null) ||
            (oldDeadline!=null&&deadline!=null&&kotlin.math.abs(oldDeadline-deadline!!)>2000)
        if(changed)notifyChanged()
        return changed
    }
    fun light(owner:SourceToken,nowMs:Long):Light? {
        if(owner!=this.owner||phase==null||nowMs<displayProducer||nowMs-displayProducer>=LEASE_MS||graceUntil?.let {nowMs>=it}==true)return null
        val seconds=deadline?.let {if(nowMs<=it)((it-nowMs+999)/1000).toInt() else null}
        return Light("unknown",phase!!,seconds,nowMs-displayProducer)
    }
    private fun clearDisplay():Boolean {
        val had=phase!=null;phase=null;deadline=null;graceUntil=null;displayProducer=Long.MIN_VALUE
        if(had)notifyChanged();return had
    }
    /** 窗口待复核/新帧暂缺只撤下显示。新producer仍必须通过现有资格和时间边界。 */
    fun invalidate(reason:String,owner:SourceToken?=null,capture:VisualCaptureToken?=null):Boolean {
        if(owner!=null&&owner!=this.owner || capture!=null&&capture!=this.capture)return false
        val temporary=reason in setOf("WINDOW_STATE_CHANGED","WINDOWS_CHANGED","WINDOW_CHANGED",
            "CONTEXT_REFRESH_PENDING","FRAME_STALE","FRAME_CLOCK_UNVERIFIED","FRAME_BEFORE_OWNER_EPOCH","NO_NEW_FRAME",
            "TRAFFIC_ELIGIBILITY_STALE","TRAFFIC_FRAME_NOT_NEW_OR_STALE",
            "WINDOW_CRITICAL_REGION_OCCLUDED","SYSTEM_OBSTRUCTION")
        if(!temporary)return clear(owner,capture)
        pending=null;phasePending=null;tracker.cancelReacquire();lastReason=reason
        return clearDisplay()
    }
    /** 资格/导航/采集边界：连同身份记忆清除；不复活boundary前的已消费帧。 */
    fun clear(owner:SourceToken?=null,capture:VisualCaptureToken?=null):Boolean {
        if(owner!=null&&owner!=this.owner || capture!=null&&capture!=this.capture)return false
        tracker.reset();reference=null;pending=null;phaseReference=null;phasePending=null;lastReason="TRAFFIC_BOUNDARY_CLEAR"
        return clearDisplay()
    }
    fun subscribe(callback:()->Unit):()->Unit {listeners.add(callback);return {listeners.remove(callback)}}
    private fun notifyChanged(){listeners.toList().forEach {it()}}
}
