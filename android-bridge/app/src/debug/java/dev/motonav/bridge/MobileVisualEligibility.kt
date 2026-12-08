package dev.motonav.bridge

enum class VisualTurn { UNAVAILABLE, UNKNOWN, LEFT, RIGHT }
data class VisualRect(val left:Int,val top:Int,val right:Int,val bottom:Int) {
    val width get()=right-left;val height get()=bottom-top
}
data class VisualCaptureToken(val generation:Long,val sessionEpoch:String)
data class VisualFrameInfo(val token:VisualCaptureToken,val width:Int,val height:Int,
    val producerElapsedMs:Long?,val rawTimestampNs:Long,val clockDomain:String,val acquiredElapsedMs:Long)
data class VisualContext(val owner:SourceToken?,val m1Owner:SourceToken?,val m1ObservedAtMs:Long?,
    val m1Marker:String,val m1Healthy:Boolean,val marker:String,val confirmation:Boolean,
    val activePackage:String?,val rootPackage:String?,val rootHealthy:Boolean,
    val screenInteractive:Boolean,val locked:Boolean,val display:VisualRect?,val rootBounds:VisualRect?,
    val windowTrusted:Boolean,val obstructed:Boolean,val readElapsedMs:Long,val minFrameElapsedMs:Long,
    val readReason:String?=null,val m1ObservationId:String?=null,val windowEligibility:org.json.JSONObject?=null,
    val mapDetached:Boolean=false,val windowsRaw:org.json.JSONObject?=null,val windowId:Int?=null,
    val startupGuidance:Boolean=false,val navigationWindowVerified:Boolean=false,
    val navigationReadReason:String?=null,val independentCapabilities:Boolean=false,val navigationSessionActive:Boolean=false,val trafficFrameBoundaryMs:Long?=null,
    /** 同一棵树解析出的当前 HUD target 文案；仅 bitmap 模式填充，仅供到达语义/取证使用。 */
    val guidanceRoad:String?=null) {
    /** 到达/目的地语义成立。只读现有字段，不做模糊推断；见 [ArrivalSemantics]。 */
    val arrivalGuidance get()=ArrivalSemantics.isDestination(guidanceRoad)
}
data class VisualEligibilityDecision(val eligible:Boolean,val reason:String)
object MobileVisualEligibility {
    const val FRAME_MAX_AGE_MS=500L
    const val CONTEXT_MAX_AGE_MS=1500L
    fun evaluate(context:VisualContext,frame:VisualFrameInfo,nowMs:Long,owner:SourceToken?,capture:VisualCaptureToken?):VisualEligibilityDecision {
        fun reject(reason:String)=VisualEligibilityDecision(false,reason)
        if(capture==null)return reject("PROJECTION_UNAVAILABLE")
        if(frame.token!=capture)return reject("CAPTURE_EPOCH_MISMATCH")
        val ui=context(context,nowMs,owner)
        if(!ui.eligible)return ui
        val display=context.display!!
        if(frame.width!=display.width || frame.height!=display.height)return reject("CAPTURE_VIEWPORT_MISMATCH")
        val at=frame.producerElapsedMs ?: return reject("FRAME_CLOCK_UNVERIFIED")
        if(nowMs<at)return reject("CLOCK_REVERSED")
        if(nowMs-at>=FRAME_MAX_AGE_MS)return reject("FRAME_STALE")
        if(at<context.minFrameElapsedMs)return reject("FRAME_BEFORE_OWNER_EPOCH")
        return VisualEligibilityDecision(true,"ELIGIBLE")
    }
    fun trafficContext(c:VisualContext,nowMs:Long,owner:SourceToken?):VisualEligibilityDecision =
        context(if(c.independentCapabilities)c.copy(readReason=c.navigationReadReason,obstructed=false) else c,nowMs,owner)
    fun trafficFrame(c:VisualContext,f:VisualFrameInfo,nowMs:Long,owner:SourceToken?,capture:VisualCaptureToken?):VisualEligibilityDecision =
        evaluate(if(c.independentCapabilities)c.copy(readReason=c.navigationReadReason,obstructed=false,minFrameElapsedMs=c.trafficFrameBoundaryMs ?: c.minFrameElapsedMs) else c,f,nowMs,owner,capture)
    fun context(context:VisualContext,nowMs:Long,owner:SourceToken?):VisualEligibilityDecision {
        fun reject(reason:String)=VisualEligibilityDecision(false,reason)
        if(owner==null)return reject("SOURCE_UNAVAILABLE")
        if(context.owner!=owner || context.m1Owner!=owner)return reject("SOURCE_GENERATION_MISMATCH")
        if(owner.source!="mobile" && !AidlVisualFusionRuntime.acceptsVisualOwner(owner))return reject("SOURCE_NOT_MOBILE")
        if(context.confirmation)return reject("NAV_CONFIRMATION_PENDING")
        val mobileOcclusionFallback = owner.source=="mobile" && context.navigationWindowVerified && context.navigationSessionActive
        if(context.m1Marker!="PRESENT" && !(mobileOcclusionFallback && context.m1Marker=="OCCLUDED"))return reject("NAV_MARKER_NOT_PRESENT")
        if(!context.m1Healthy)return reject("M1_CONTEXT_UNAVAILABLE")
        val observed=context.m1ObservedAtMs ?: return reject("M1_CONTEXT_UNAVAILABLE")
        if(nowMs<observed || nowMs<context.readElapsedMs)return reject("CLOCK_REVERSED")
        if(nowMs-observed>=CONTEXT_MAX_AGE_MS || nowMs-context.readElapsedMs>=CONTEXT_MAX_AGE_MS)return reject("M1_CONTEXT_STALE")
        if(!context.screenInteractive)return reject("SCREEN_OFF")
        if(context.locked)return reject("SCREEN_LOCKED")
        context.readReason?.let {return reject(it)}
        if(context.rootPackage==null)return reject("ROOT_UNAVAILABLE")
        if(context.rootPackage!="com.autonavi.minimap" || (context.activePackage!="com.autonavi.minimap" && !context.navigationWindowVerified))return reject("ACTIVE_PACKAGE_CONFLICT")
        if(!context.rootHealthy)return reject("TREE_UNREADABLE")
        if(context.marker!="PRESENT" && !(mobileOcclusionFallback && context.marker=="OCCLUDED"))return reject(if(context.marker=="ABSENT") "NAV_MARKER_MISSING" else "NAV_MARKER_AMBIGUOUS")
        val display=context.display ?: return reject("VIEWPORT_UNSUPPORTED")
        if(display.left!=0 || display.top!=0 || display.width<=0 || display.height<=display.width || context.rootBounds!=display)return reject("VIEWPORT_UNSUPPORTED")
        if(!context.windowTrusted)return reject("ACTIVE_WINDOW_UNCONFIRMED")
        if(context.obstructed)return reject("SYSTEM_OBSTRUCTION")
        return VisualEligibilityDecision(true,"ELIGIBLE")
    }
}
