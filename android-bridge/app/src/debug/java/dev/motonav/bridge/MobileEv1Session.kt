package dev.motonav.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** 单次手动开启的证据采集；不具备修改导航、数据源、权限或 BLE 的能力。 */
class MobileEv1Session(private val directory:File,private val evidence:MobileEv1Evidence,
    private val clock:()->CaptureTime,private val environment:()->JSONObject,
    private val dispatch:(()->Unit)->Unit,private val sink:(JSONObject)->Unit={}) {
    private val writer=BackgroundWriter(8,"mobile-ev1-manifest")
    private var health=WriteHealth()
    var phase="IDLE";private set
    var runId:String?=null;private set
    var lastError:String?=null;private set
    private var binding:MobileEv1Evidence.Binding?=null
    private var one:MobileEv1Log?=null;private var two:MobileEv1Log?=null;private var three:MobileEv1Log?=null
    private var visual:MobileEv1VisualEndpoint?=null
    private var manifest=JSONObject()
    private val marks=mutableListOf<JSONObject>()
    private var start:JSONObject?=null
    private var config=JSONObject()
    fun start(token:SourceToken,m1:MobileEv1Log,m2:MobileEv1Log,capture:MobileEv1VisualEndpoint,configuration:JSONObject,
        activeOwner:()->SourceToken?={token},onActive:()->Unit={}):String {
        check(phase !in setOf("RECOVERING","STARTING","ACTIVE","SEALING")) {"EV1 已在采集、封存或恢复，请稍候"}
        check(token.source=="mobile" && !m1.ev1Closed && !m2.ev1Closed && !capture.log.ev1Closed && capture.owner==token && capture.running()) {"高德手机版日志写入器未就绪"}
        val time=clock()
        val id="EV1-"+DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.of("Asia/Shanghai"))
            .format(Instant.ofEpochMilli(time.wallTimeMs))+"-"+UUID.randomUUID().toString().take(8)
        val b=MobileEv1Evidence.Binding(id,token,time.elapsedRealtimeMs,capture.token);binding=b;runId=id;one=m1;two=m2;three=capture.log;visual=capture;marks.clear();lastError=null
        config=JSONObject(configuration.toString());phase="STARTING";health=WriteHealth()
        manifest=JSONObject().put("schema","mobile-ev1-v2").put("runId",id).put("owner",layoutOwner(token))
            .put("environment",JSONObject(environment().toString())).put("config",config).put("status",phase)
            .put("requiredStreams",JSONArray(listOf("m1","m2a","m2b")))
            .put("visualCapture",JSONObject().put("sessionEpoch",capture.token.sessionEpoch).put("captureGeneration",capture.token.generation)
                .put("owner",layoutOwner(capture.owner)).put("sourceDirectoryId",capture.token.sessionEpoch))
            .put("systemRecording","USER_SUPPLIED_ONLY；录屏由用户提供，不搜索 DCIM 或 Movies")
            .put("probeEvidence","NOT_COLLECTED_BY_EV1；EV1 不开启或搜索已有探针记录")
            .put("markCount",0).put("evidenceMeaning","只提供候选时间窗，不判定视觉真值，也不宣称 EV1 外出验证通过")
        start=sync("SYNC_START",time,false);manifest.put("start",start)
        var completed=0
        fun eligible()=activeOwner()==token && !m1.ev1Closed && !m2.ev1Closed && !capture.log.ev1Closed && capture.running()
        fun barrier()=dispatch {
            if(binding===b && phase=="STARTING" && ++completed==3) {
                if(!eligible())seal(activeOwner(),false,"START_ABORTED_OWNER_OR_LOGGER_CHANGED")
                else {
                    manifest.put("status","ACTIVE");saveManifest(after={if(binding===b && phase=="STARTING") {
                        if(eligible()) {phase="ACTIVE";onActive()} else seal(activeOwner(),false,"START_ABORTED_OWNER_OR_LOGGER_CHANGED")
                    }},fatal=true)
                }
            }
        }
        // 先保存最新记录指针，再写入带采集编号的标记或数据。
        // 建立记录期间若进程中断，可恢复这一份已知记录，不搜索历史目录。
        saveManifest(after={
            if(binding===b && phase=="STARTING") {
                if(!eligible())seal(activeOwner(),false,"START_ABORTED_OWNER_OR_LOGGER_CHANGED")
                else {
                    evidence.activate(b);writeSync(checkNotNull(start));m1.flush(::barrier);m2.flush(::barrier);capture.log.flush(::barrier)
                }
            }
        },fatal=true)
        return id
    }
    private fun sync(event:String,time:CaptureTime,emit:Boolean=true):JSONObject {
        val b=checkNotNull(binding)
        val common=JSONObject().put("runId",b.runId).put("event",event).put("wallTimeMs",time.wallTimeMs)
            .put("wallClockMs",time.wallTimeMs).put("elapsedRealtimeMs",time.elapsedRealtimeMs)
            .put("owner",layoutOwner(b.token)).put("environment",manifest.getJSONObject("environment")).put("config",config)
        if(event=="MARK")common.put("markId","MARK_%03d".format(marks.size+1))
        if(emit)writeSync(common)
        return common
    }
    private fun writeSync(common:JSONObject) {
        val row=JSONObject(common.toString()).put("kind","ev1_sync").put("sync",JSONObject(common.toString()))
        // 公共字段只生成一次；各写入器仅补充健康计数和日志序号。
        one!!.recordSync(JSONObject(row.toString()));two!!.recordSync(JSONObject(row.toString()))
        three!!.recordSync(JSONObject(row.toString()).put("sessionEpoch",visual!!.token.sessionEpoch).put("captureGeneration",visual!!.token.generation))
        sink(JSONObject(common.toString()))
    }
    fun mark():JSONObject {
        check(phase=="ACTIVE") {"EV1 当前未在采集"};check(marks.size<100) {"手动标记数量已达到上限"}
        val row=sync("MARK",clock());marks.add(row);manifest.put("markCount",marks.size).put("marks",JSONArray(marks));saveManifest()
        return row
    }
    fun stop(activeOwner:SourceToken?) {
        check(phase=="ACTIVE") {"EV1 未在采集，或已经开始封存"}
        seal(activeOwner,true)
    }
    private fun seal(activeOwner:SourceToken?,writeEnd:Boolean,initialWarning:String?=null) {
        val b=checkNotNull(binding);phase="SEALING"
        val end=if(writeEnd)sync("SYNC_END",clock()) else null;evidence.end(b)
        val warnings=JSONArray()
        initialWarning?.let(warnings::put)
        if(activeOwner!=b.token)warnings.put("SOURCE_GENERATION_CHANGED")
        if(one!!.ev1Closed || two!!.ev1Closed || three!!.ev1Closed)warnings.put("LOG_ENDPOINT_CLOSED_DURING_RUN")
        if(visual?.running?.invoke()!=true)warnings.put("M2B_CAPTURE_LOST")
        manifest.put("end",end ?: JSONObject.NULL).put("activeOwnerAtStop",layoutOwner(activeOwner)).put("status",phase).put("warnings",warnings)
        saveManifest()
        val results=JSONObject();var completed=0
        fun sealed(name:String,row:JSONObject)=dispatch {
            if(binding!==b || phase!="SEALING")return@dispatch
            results.put(name,row)
            if(++completed!=3)return@dispatch
            for(key in listOf("m1","m2a","m2b")) {
                val r=results.getJSONObject(key);val h=r.getJSONObject("health")
                if(r.has("error") || r.optLong("missingRecords")>0 || !r.optBoolean("syncStartPresent") || !r.optBoolean("syncEndPresent") ||
                    r.optLong("duplicateRecords")>0 || r.optInt("malformedSourceLines")>0 || h.optLong("dropped")>0 || h.optLong("failures")>0 || h.optLong("budgetDropped")>0)
                    warnings.put("${key.uppercase()}_EVIDENCE_INCOMPLETE")
            }
            val captureSeal=results.getJSONObject("m2b").getJSONObject("health").optJSONObject("captureSeal")
            if(captureSeal==null || captureSeal.optInt("ownedImageLeases",-1)!=0 || !captureSeal.optBoolean("resourceReleaseAttempted"))
                warnings.put("M2B_RESOURCE_RELEASE_UNCONFIRMED")
            val finalHealth=JSONObject().put("m1",results.getJSONObject("m1").getJSONObject("health"))
                .put("m2a",results.getJSONObject("m2a").getJSONObject("health"))
                .put("m2b",results.getJSONObject("m2b").getJSONObject("health"))
            manifest.put("logs",results).put("health",finalHealth).put("status",if(warnings.length()==0)"SEALED" else "INCOMPLETE")
            val snapshot=JSONObject(manifest.toString());val target=File(directory,b.runId)
            val capturedHealth=health
            writer.control(capturedHealth) {
                try {
                    // 这一写入屏障排在所有开始、标记和封存元数据之后。
                    // 在这里取得最终计数，避免主线程提前读取。
                    val exportedHealth=snapshot.getJSONObject("health").put("ev1ManifestWriter",ev1Health(capturedHealth))
                    if(capturedHealth.failures>0 || capturedHealth.dropped>0) {
                        snapshot.getJSONArray("warnings").put("EV1_MANIFEST_IO_FAILURE")
                        snapshot.put("status","INCOMPLETE")
                    }
                    ev1StableText(File(target,"health.json"),exportedHealth.toString(2))
                    ev1StableText(File(target,"manifest.json"),snapshot.toString(2))
                    ev1StableText(File(directory,"latest.json"),snapshot.toString(2))
                    dispatch {if(binding===b) {phase=snapshot.getString("status");binding=null}}
                } catch(e:Exception) {capturedHealth.fail(e);dispatch {phase="ERROR";lastError=e.toString();binding=null}}
            }
        }
        val target=File(directory,b.runId)
        one!!.seal(b.runId,File(target,"m1-decisions.jsonl"),b.count("m1")) {sealed("m1",it)}
        two!!.seal(b.runId,File(target,"m2a-decisions.jsonl"),b.count("m2a")) {sealed("m2a",it)}
        try {visual!!.stop {
            three!!.seal(b.runId,File(target,"m2b-observations.jsonl"),b.count("m2b")) {sealed("m2b",it)}
        }} catch(e:Exception) {
            three!!.health.fail(e)
            sealed("m2b",JSONObject().put("error",e.toString()).put("health",ev1Health(three!!.health)))
        }
    }
    /** 只恢复最新指针明确指定的记录，不自动恢复采集或导航，也不伪造结束标记。 */
    fun recover(m1Directory:File,m2Directory:File,m3Root:File?=null) {
        check(phase=="IDLE");phase="RECOVERING"
        writer.control(health) {
            try {
                val latest=File(directory,"latest.json")
                if(!latest.isFile) {dispatch {phase="IDLE"};return@control}
                val saved=JSONObject(latest.readText(Charsets.UTF_8));val id=saved.getString("runId")
                check(id.matches(Regex("EV1-\\d{8}-\\d{6}-[a-f0-9]{8}")) && saved.optString("schema") in setOf("mobile-ev1-v1","mobile-ev1-v2"))
                // 最终快照先于最新指针保存。恢复时只修补过期指针，
                // 不用后来轮转的日志覆盖已经封存的证据。
                val fixed=File(directory,"$id/manifest.json")
                val final=if(fixed.isFile)runCatching {JSONObject(fixed.readText(Charsets.UTF_8))}.getOrNull() else null
                if(final!=null && final.optString("runId")==id && ev1FinalSnapshotValid(File(directory,id),final)) {
                    ev1StableText(latest,final.toString(2))
                    dispatch {runId=id;phase=final.getString("status")}
                    return@control
                }
                dispatch {
                    runId=id
                    if(saved.optString("status") !in setOf("STARTING","ACTIVE","SEALING")) {
                        phase=saved.optString("status","ERROR");return@dispatch
                    }
                    val warnings=saved.optJSONArray("warnings") ?: JSONArray()
                    warnings.put("PROCESS_INTERRUPTED").put("TAIL_AND_FINAL_COUNTERS_UNKNOWN")
                    if(!saved.has("end"))saved.put("end",JSONObject.NULL)
                    if(saved.isNull("end"))warnings.put("SYNC_END_UNAVAILABLE")
                    saved.put("warnings",warnings).put("status","INCOMPLETE").put("recoveredBy",environment())
                    val results=JSONObject();var completed=0
                    val v2=saved.optString("schema")=="mobile-ev1-v2"
                    fun recovered(name:String,result:JSONObject)=dispatch {
                        results.put(name,result)
                        if(++completed!=(if(v2)3 else 2))return@dispatch
                        val h=JSONObject().put("m1",results.getJSONObject("m1").getJSONObject("health"))
                            .put("m2a",results.getJSONObject("m2a").getJSONObject("health"))
                        if(v2)h.put("m2b",results.getJSONObject("m2b").getJSONObject("health"))
                        saved.put("logs",results).put("health",h)
                        writer.control(health) {
                            try {
                                val target=File(directory,id)
                                ev1StableText(File(target,"health.json"),h.toString(2))
                                ev1StableText(File(target,"manifest.json"),saved.toString(2))
                                ev1StableText(File(directory,"latest.json"),saved.toString(2))
                                dispatch {phase="INCOMPLETE"}
                            } catch(e:Exception) {health.fail(e);dispatch {lastError=e.toString();phase="ERROR"}}
                        }
                    }
                    val target=File(directory,id)
                    MobileDecisionLog.recoverSeal(m1Directory,id,File(target,"m1-decisions.jsonl")) {recovered("m1",it)}
                    MobileLayoutLog.recoverSeal(m2Directory,id,File(target,"m2a-decisions.jsonl")) {recovered("m2a",it)}
                    if(v2) {
                        val source=saved.optJSONObject("visualCapture")?.optString("sourceDirectoryId").orEmpty()
                        if(m3Root!=null && source.matches(Regex("[A-Za-z0-9_-]{1,100}")))
                            MobileVisualLog.recoverSeal(File(m3Root,source),id,File(target,"m2b-observations.jsonl")) {recovered("m2b",it)}
                        else recovered("m2b",JSONObject().put("error","M2B_RECOVERY_DIRECTORY_UNAVAILABLE")
                            .put("health",JSONObject().put("dropped",JSONObject.NULL).put("failures",JSONObject.NULL)))
                    }
                }
            } catch(e:Exception) {health.fail(e);dispatch {lastError=e.toString();phase="ERROR"}}
        }
    }
    private fun saveManifest(after:(()->Unit)?=null,fatal:Boolean=false) {
        val id=checkNotNull(runId);val snapshot=JSONObject(manifest.toString())
        val capturedHealth=health
        writer.control(capturedHealth) {
            try {
                ev1StableText(File(directory,"$id/manifest.json"),snapshot.toString(2))
                ev1StableText(File(directory,"latest.json"),snapshot.toString(2))
                after?.let {dispatch(it)}
            } catch(e:Exception) {capturedHealth.fail(e);dispatch {
                if(runId==id) {
                    lastError=e.toString()
                    if(fatal) {binding?.let(evidence::end);binding=null;phase="ERROR"}
                }
            }}
        }
    }
}
