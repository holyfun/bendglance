package dev.motonav.bridge

import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** 独立诊断生命周期，不拥有投影、导航source或BLE。旧writer仅能完成旧目录。 */
class RideCaptureSession(private val root:File,private val clock:()->CaptureTime,
    private val build:()->JSONObject,private val maxBytes:Long=128L*1024*1024) {
    @Volatile var log:MobileVisualLog?=null;private set
    @Volatile var runId:String?=null;private set
    @Volatile var phase="NOT_STARTED";private set
    @Volatile private var last:MobileVisualLog?=null
    @Volatile private var indexHealth=WriteHealth()
    private val indexWriter=BackgroundWriter(4,"ride-index")
    private var started=Long.MAX_VALUE
    private var lastTraffic:JSONObject?=null
    private val frames=linkedMapOf<String,JSONObject>()
    fun recover() {
        val index=root.resolve("latest.json");if(!index.isFile)return
        val id=JSONObject(index.readText()).optString("runId")
        if(!id.matches(Regex("RIDE-[A-Za-z0-9_-]+")))return
        val file=root.resolve("$id/manifest.json");if(!file.isFile)return
        val m=JSONObject(file.readText())
        if(!m.optBoolean("sealed")) {
            m.put("status","INTERRUPTED").put("recoveredWallTimeMs",clock().wallTimeMs)
                .put("note","旧进程最终计数未知；未继续写入旧run")
            ev1StableText(file,m.toString(2))
        }
    }
    @Synchronized fun start(segmentBytes:Long=4L*1024*1024):String {
        stop {}
        val t=clock();val id="RIDE-"+DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(t.wallTimeMs))+"-"+UUID.randomUUID().toString().take(8)
        val manifest=build().put("schema","ride-diagnostics-v1").put("schemaVersion",1).put("runId",id)
            .put("startedWallTimeMs",t.wallTimeMs).put("startedElapsedRealtimeMs",t.elapsedRealtimeMs)
            .put("sealed",false).put("status","ACTIVE").put("fullFramesPersisted",false).put("replaySupported",false)
        val next=MobileVisualLog(root.resolve(id),manifest,maxBytes=maxBytes,ev1=MobileEv1Evidence(),segmentSizeBytes=segmentBytes)
        runId=id;log=next;last=next;started=t.elapsedRealtimeMs;frames.clear();lastTraffic=null;phase="STARTING"
        next.recordSync(JSONObject().put("kind","ride_lifecycle").put("event","RIDE_START").put("runId",id)
            .put("wallTimeMs",t.wallTimeMs).put("elapsedRealtimeMs",t.elapsedRealtimeMs))
        // 索引写入按Start顺序串行；不得在record共用的锁内fsync。
        val currentIndexHealth=WriteHealth();indexHealth=currentIndexHealth
        val ready=java.util.concurrent.atomic.AtomicInteger()
        fun readyPart() {if(ready.incrementAndGet()==2)synchronized(this@RideCaptureSession){if(log===next)phase="ACTIVE"}}
        indexWriter.control(currentIndexHealth) {ev1StableText(root.resolve("latest.json"),JSONObject().put("runId",id).toString());readyPart()}
        next.flush {readyPart()}
        return id
    }
    private fun frameKey(r:JSONObject)=listOf(r.optString("sessionEpoch"),r.optLong("captureGeneration"),r.optLong("producerElapsedMs",-1)).joinToString(":")
    @Synchronized fun record(input:JSONObject) {
        val target=log ?: return
        try {
            val r=JSONObject(input.toString())
            val now=clock();val at=if(r.has("elapsedRealtimeMs"))r.optLong("elapsedRealtimeMs") else now.elapsedRealtimeMs
            if(at<started || r.has("producerElapsedMs")&&!r.isNull("producerElapsedMs")&&r.optLong("producerElapsedMs")<started)return
            if(r.has("runId"))r.put("captureRunId",r.get("runId"))
            r.put("runId",runId).put("diagnosticSchemaVersion",1).put("elapsedRealtimeMs",at)
                .put("monotonicTimestamp",at).put("wallTimeMs",r.optLong("wallTimeMs",now.wallTimeMs))
            when(r.optString("kind")) {
                "frame" -> {
                    val id=listOf(r.optString("sessionEpoch"),r.optLong("captureGeneration"),r.optLong("viewportGeneration"),r.optLong("producerElapsedMs",r.optLong("debugSeq"))).joinToString(":")
                    r.put("frameId",id).put("sourceFormat","RGBA_8888").put("sourceFormatProvenance","CURRENT_MEDIAPROJECTION_CONFIGURATION")
                    if(frames.size>=32)frames.remove(frames.keys.first())
                    frames[frameKey(r)]=JSONObject().put("frameId",id).put("viewportGeneration",r.optLong("viewportGeneration"))
                }
                "traffic_light_candidate" -> {
                    frames[frameKey(r)]?.let {f->r.put("frameId",f.get("frameId")).put("viewportGeneration",f.get("viewportGeneration"))}
                    lastTraffic=JSONObject(r.toString())
                }
                "m1_publication" -> lastTraffic?.let {tl->
                    r.put("lastTrafficFrameId",tl.opt("frameId") ?: JSONObject.NULL).put("lastTrafficReason",tl.opt("reason"))
                        .put("lastTrafficProducerElapsedMs",tl.opt("producerElapsedMs")).put("correlationKind","LAST_OBSERVED_NOT_CAUSAL")
                }
            }
            target.record(r)
        } catch(e:Exception) {target.health.fail(e)}
    }
    @Synchronized fun stop(done:()->Unit) {
        val target=log ?: run {done();return};val id=runId!!;val t=clock();val ownedIndexHealth=indexHealth;log=null;phase="SEALING"
        target.recordSync(JSONObject().put("kind","ride_lifecycle").put("event","RIDE_END").put("runId",id)
            .put("wallTimeMs",t.wallTimeMs).put("elapsedRealtimeMs",t.elapsedRealtimeMs))
        target.close("RIDE_STOP") {
          indexWriter.control(ownedIndexHealth) {
            try {
                val h=target.counters().put("sealed",true).put("stopReason","RIDE_STOP")
                    .put("indexWriterErrors",ownedIndexHealth.failures).put("indexWriterLastError",ownedIndexHealth.lastError ?: JSONObject.NULL)
                val status=if(h.optLong("writerErrors")+h.optLong("indexWriterErrors")>0)"INCOMPLETE" else if(h.optLong("recordsDropped")>0)"SEALED_WITH_DROPS" else "SEALED"
                val m=JSONObject(target.directory.resolve("manifest.json").readText()).put("sealed",true).put("status",status)
                    .put("stoppedWallTimeMs",t.wallTimeMs).put("stoppedElapsedRealtimeMs",t.elapsedRealtimeMs)
                    .put("health",h).put("segments",org.json.JSONArray(diagnosticSegmentFiles(target.directory).map {f->
                        JSONObject().put("name",f.name).put("bytes",f.length()).put("sha256",ev1Sha(f))}))
                // health先完成；只有最后原子替换终态manifest后才允许导出。
                ev1StableText(target.directory.resolve("health.json"),h.toString(2))
                ev1StableText(target.directory.resolve("manifest.json"),m.toString(2))
                synchronized(this){if(runId==id&&log==null)phase=status}
            } catch(e:Exception) {
                target.health.fail(e)
                runCatching {ev1StableText(target.directory.resolve("health.json"),target.counters().put("sealed",false).put("recordingState","INCOMPLETE").toString(2))}
                synchronized(this){if(runId==id)phase="INCOMPLETE"}
            } finally {done()}
          }
        }
    }
    fun health()= ((log ?: last)?.counters() ?: JSONObject()).put("indexWriterErrors",indexHealth.failures)
        .put("indexWriterLastError",indexHealth.lastError ?: JSONObject.NULL)
}
