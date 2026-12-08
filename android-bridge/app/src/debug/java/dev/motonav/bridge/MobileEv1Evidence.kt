package dev.motonav.bridge

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** 只读诊断旁路；不是数据源、发布器或检测器。 */
class MobileEv1Evidence {
    companion object {val shared=MobileEv1Evidence()}
    class Binding(val runId:String,val token:SourceToken,val startElapsedMs:Long=0,val capture:VisualCaptureToken?=null) {
        private val sequences=mapOf("m1" to AtomicLong(),"m2a" to AtomicLong(),"m2b" to AtomicLong())
        private fun counter(source:String)=requireNotNull(sequences[source]) {"Unknown EV1 stream: $source"}
        fun next(source:String)=counter(source).incrementAndGet()
        fun count(source:String)=counter(source).get()
    }
    @Volatile var binding:Binding?=null;private set
    var m1Token:SourceToken?=null;private set
    var m2Token:SourceToken?=null;private set
    var m1:MobileDecisionLog?=null;private set
    var m2:MobileLayoutLog?=null;private set
    var m2b:MobileEv1VisualEndpoint?=null;private set
    var owner:()->SourceToken?={null};private set
    // m1 与 m2b 两个线程都会用到：m1 写、视觉采集 worker 读（到达取证）。写一次读多次，只加可见性。
    @Volatile var lastM1:JSONObject?=null;private set
    var lastPublication:JSONObject?=null;private set
    var lastM2:JSONObject?=null;private set
    var lastM3:JSONObject?=null;private set
    var bridgeStatus="尚未收到 Bridge 状态";private set
    var bridgeSeenMs:Long?=null;private set
    fun attachM1(token:SourceToken,activeOwner:()->SourceToken?,log:MobileDecisionLog) {
        m1Token=token;owner=activeOwner;m1=log;lastM1=null;lastPublication=null
    }
    fun attachM2(token:SourceToken,log:MobileLayoutLog) {m2Token=token;m2=log;lastM2=null}
    fun attachM2b(endpoint:MobileEv1VisualEndpoint) {m2b=endpoint;lastM3=null}
    @Synchronized fun detachM2b(endpoint:MobileEv1VisualEndpoint) {if(m2b===endpoint) {m2b=null;lastM3=null}}
    @Synchronized fun detachVisual(token:SourceToken) {
        if(m1Token==token) {m1Token=null;m1=null;owner={null};lastM1=null;lastPublication=null}
        if(m2Token==token) {m2Token=null;m2=null;lastM2=null}
    }
    fun ownsVisual(log:MobileEv1Log)=binding!=null && m2b?.log===log && m2b?.owner==binding?.token
    fun bridge(status:String,nowMs:Long) {bridgeStatus=status;bridgeSeenMs=nowMs}
    fun activate(captured:Binding) {
        check(binding==null) {"已有 EV1 采集正在运行"}
        binding=captured
    }
    fun end(captured:Binding) {if(binding===captured)binding=null}
    fun decorate(source:String,row:JSONObject):JSONObject {
        require(source in setOf("m1","m2a","m2b")) {"Unknown EV1 stream: $source"}
        if(source=="m1" && row.optString("kind")=="observation")lastM1=JSONObject(row.toString())
        if(source=="m1" && row.optString("kind")=="publication")lastPublication=JSONObject(row.toString())
        if(source=="m2a" && row.optString("kind")=="decision")lastM2=JSONObject(row.toString())
        fun captureMatches(c:VisualCaptureToken?)=c!=null && row.optString("sessionEpoch")==c.sessionEpoch &&
            row.optLong("captureGeneration",-1)==c.generation
        val b=binding
        val ownerRow=row.optJSONObject("capturedOwner") ?: row.optJSONObject("owner")
        if(b!=null && ownerRow?.optString("instanceId")==b.token.instanceId &&
            ownerRow.optString("source")==b.token.source && ownerRow.optLong("generation")==b.token.generation &&
            (source!="m2b" || captureMatches(b.capture)))
            row.put("runId",b.runId).put("ev1RecordSeq",b.next(source))
        if(source=="m2b" && row.optString("kind") in setOf("frame","availability") && captureMatches(m2b?.token))lastM3=JSONObject(row.toString())
        return row
    }
}
