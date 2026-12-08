package dev.motonav.bridge

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File

/** 仅观察；record的任何异常都不得越过诊断边界。 */
object RideCaptureRuntime {
    @Volatile private var session:RideCaptureSession?=null
    fun initialize(context:Context) {
        if(session!=null)return
        val s=RideCaptureSession(File(context.filesDir,"ride-captures"),
            {CaptureTime(System.currentTimeMillis(),SystemClock.elapsedRealtime())},{JSONObject()
                .put("apkVersion",BuildConfig.VERSION_NAME).put("buildId",BuildConfig.EV1_BUILD_ID)
                .put("captureRunId",MobileVisualRuntime.fence.current?.sessionEpoch ?: JSONObject.NULL)
                .put("captureGeneration",MobileVisualRuntime.fence.current?.generation ?: JSONObject.NULL)
                .put("owner",layoutOwner(MobileEv1Evidence.shared.owner()))})
        runCatching {s.recover()};session=s
    }
    fun start()=requireNotNull(session).start()
    fun startRotationSmoke()=requireNotNull(session).start(16L*1024)
    fun stop()=session?.stop {}
    fun record(row:JSONObject) {try {session?.record(row)}catch(_:Exception) { /* 日志失败不能影响导航。 */ }}
    fun semantic(row:JSONObject) {
        if(session?.log==null)return
        try {
            val k=row.optString("kind")
            if(k=="publication"&&row.optString("origin")!="ble")return
            if(k !in setOf("observation","publication","lifecycle"))return
            val r=JSONObject(row.toString()).put("kind","m1_$k")
            if(k=="publication") {
                val state=MobileTrafficLightRuntime.state
                val now=SystemClock.elapsedRealtime();val e=MobileVisualRuntime.inputs.snapshot().eligibility
                r.put("trafficStateAtPublication",JSONObject().put("reason",state.lastReason)
                    .put("trackId",state.track?.id ?: JSONObject.NULL).put("trackLastSeenElapsedMs",state.track?.lastSeenElapsed ?: JSONObject.NULL)
                    .put("cachedGateReason",e?.trafficReason ?: e?.reason ?: "NO_SNAPSHOT")
                    .put("contextAgeMs",e?.let {now-it.readElapsedMs} ?: JSONObject.NULL)
                    .put("cachedGateAtLogTime",MobileEv1Evidence.shared.owner()?.let {MobileTrafficLightEligibility.allows(MobileVisualRuntime.inputs.snapshot(),it,now)} ?: false))
            }
            record(r)
        } catch(_:Exception) {}
    }
    fun boundary(token:VisualCaptureToken,reason:String) {
        if(session?.log==null)return
        try {val now=SystemClock.elapsedRealtime();record(JSONObject().put("kind","traffic_light_boundary")
            .put("sessionEpoch",token.sessionEpoch).put("captureGeneration",token.generation)
            .put("elapsedRealtimeMs",now).put("wallTimeMs",System.currentTimeMillis()).put("reason",reason)
            .put("resultReason",MobileTrafficLightRuntime.state.lastReason)
            .put("trackId",MobileTrafficLightRuntime.state.track?.id ?: JSONObject.NULL))}catch(_:Exception) {}
    }
    fun tick(){session?.log?.healthTick()}
    fun status():String {
        val s=session ?: return "路测记录：未初始化"
        val h=s.health();val state=h.optString("recordingState")
        val error=h.optLong("writerErrors")+h.optLong("indexWriterErrors");val total=h.optLong("recordsDropped")
        val head=when {error>0->"警告：记录写入异常"
            state=="BUDGET_EXHAUSTED"->"警告：路测总容量耗尽，关键记录正在丢失"
            s.phase=="ACTIVE"->"新路测记录进行中（NEW RUN ACTIVE）"
            s.phase=="NOT_STARTED"->"未开始独立路测记录"
            s.phase=="SEALED"->"路测已封存"
            s.phase=="SEALED_WITH_DROPS"->"路测已封存，存在诊断丢弃"
            else->"路测记录：${s.phase}"}
        val at=h.optLong("lastWriteAt");val age=if(at>0)System.currentTimeMillis()-at else -1
        return "$head\n编号：${s.runId ?: "--"}\n写入异常 $error／队列丢弃 ${h.optLong("queueDropped")}／总丢弃 $total／容量丢弃 ${h.optLong("budgetDropped")}\n"+
            "分段 ${h.optString("currentSegment","--")}（${h.optLong("segmentBytes")}B）／已轮转 ${h.optLong("rotatedSegmentCount")}\n"+
            "累计 ${h.optLong("totalRunBytes")}B／可记录余量 ${h.optLong("budgetRemaining")}B／已写 ${h.optLong("recordsWritten")}条\n"+
            "尾部：${if(at==0L)"等待首次写入" else if(age in 0..3000)"持续更新（${age}ms前）" else "未持续更新（${age}ms前）"}\n"+
            "${if(error==0L&&at>0)"Writer当前无异常" else "需核对Writer"}；READY只表示可采集，不代表灯正确。"
    }
}
