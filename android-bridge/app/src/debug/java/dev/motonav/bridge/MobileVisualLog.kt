package dev.motonav.bridge
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class MobileVisualLog(val directory:File,manifest:JSONObject,private val maxBytes:Long=128L*1024*1024,
    private val writer:BackgroundWriter=BackgroundWriter(128,"mobile-visual-log"),
    private val ev1:MobileEv1Evidence=MobileEv1Evidence.shared,segmentSizeBytes:Long=4L*1024*1024):MobileEv1Log {
    override val health=WriteHealth()
    private val tickHealth=WriteHealth();private val tickPending=java.util.concurrent.atomic.AtomicBoolean()
    private val budget=AtomicLong();private val written=AtomicLong()
    private val runManifest=JSONObject(manifest.toString())
    private val segmentLimit=minOf(segmentSizeBytes,(maxBytes/4).coerceAtLeast(1))
    private val verboseLimit=maxBytes/4
    private var segment=0;private var segmentBytes=0L;private var totalBytes=0L;private var verboseBytes=0L
    private val writeDropped=AtomicLong()
    private var controlBytes=0L;private val controlBudget=64L*1024
    private var lastWrite=0L;private var healthWritten=0L;private var full=false
    private val lostReasons=linkedMapOf<String,Long>();private val lostTypes=linkedMapOf<String,Long>()
    @Volatile private var live=JSONObject()
    private fun segmentName()=if(segment==0) "observations.jsonl" else String.format(java.util.Locale.ROOT,"observations-%03d.jsonl",segment)
    private fun refresh() {live=JSONObject().put("runId",runManifest.optString("runId"))
        .put("currentSegment",segmentName()).put("segmentBytes",segmentBytes).put("totalRunBytes",totalBytes)
        .put("budgetRemaining",(maxBytes-(totalBytes-controlBytes)).coerceAtLeast(0)).put("dataBudgetBytes",maxBytes).put("controlBudgetBytes",controlBudget).put("totalBudgetBytes",maxBytes+controlBudget)
        .put("segmentLimitBytes",segmentLimit).put("verboseBudgetBytes",verboseLimit).put("verboseBytes",verboseBytes)
        .put("rotatedSegmentCount",segment).put("lastWriteAt",lastWrite)
        .put("recordingState",if(full) "BUDGET_EXHAUSTED" else if(sealed) "SEALED" else "ACTIVE")
        .put("droppedByReason",JSONObject(lostReasons.toMap())).put("droppedByType",JSONObject(lostTypes.toMap()))}
    private fun persistHealth(force:Boolean=false) {
        val now=System.nanoTime()/1_000_000;if(!force&&now-healthWritten<1000)return
        ev1StableText(directory.resolve("health.json"),counters().put("sealed",sealed).toString(2));healthWritten=now
    }
    private fun loss(reason:String,kind:String) {budget.incrementAndGet();lostReasons[reason]=(lostReasons[reason] ?: 0)+1
        lostTypes[kind]=(lostTypes[kind] ?: 0)+1;refresh();persistHealth(reason=="TOTAL_BUDGET_EXHAUSTED"&&budget.get()==1L)}
    private fun append(row:JSONObject,control:Boolean=false) {
        val bytes=(row.toString()+"\n").toByteArray(Charsets.UTF_8);val kind=row.optString("kind","unknown")
        val verbose=kind=="asset_transfer" && row.optString("event") in setOf("NAV_REQUEST","NAV_FIRST","NAV_DUPLICATE_COALESCED","REUSE","KEEP_REQUESTED","WRITE")
        if(control && controlBytes+bytes.size>controlBudget) {loss("CONTROL_BUDGET_EXHAUSTED",kind);return}
        if(!control && bytes.size>segmentLimit) {loss("RECORD_TOO_LARGE",kind);return}
        if(!control && totalBytes-controlBytes+bytes.size>maxBytes) {full=true;loss("TOTAL_BUDGET_EXHAUSTED",kind);return}
        if(!control && verbose && verboseBytes+bytes.size>verboseLimit) {loss("VERBOSE_RESERVE",kind);return}
        // 生命周期标记独立保留小额空间；它们不是高频数据，最终文件仍有有界元数据开销。
        if(segmentBytes>0&&segmentBytes+bytes.size>segmentLimit){segment++;segmentBytes=0}
        directory.resolve(segmentName()).appendBytes(bytes);segmentBytes+=bytes.size;totalBytes+=bytes.size
        if(control)controlBytes+=bytes.size
        if(verbose)verboseBytes+=bytes.size
        written.incrementAndGet();lastWrite=System.currentTimeMillis();refresh();persistHealth()
    }
    private fun decorate(row:JSONObject):JSONObject {
        val r=JSONObject(row.toString()).put("diagnosticSchemaVersion",1)
        if(r.has("elapsedRealtimeMs"))r.put("monotonicTimestamp",r.get("elapsedRealtimeMs"))
        r.put("eventType",r.optString("kind","unknown"))
        if(!r.has("runId")&&runManifest.has("runId"))r.put("runId",runManifest.get("runId"))
        if(r.optString("kind")=="frame"&&!r.has("frameId"))r.put("frameId",listOf(r.optString("sessionEpoch"),r.optLong("captureGeneration"),
            r.optLong("viewportGeneration"),r.optLong("producerElapsedMs",r.optLong("debugSeq"))).joinToString(":"))
        return r
    }
    private val completionLock=Any();private val completedCallbacks=mutableListOf<()->Unit>()
    @Volatile var sealed=false;private set
    @Volatile private var closed=false
    @Volatile var captureStopReason:String?=null;private set
    @Volatile var captureSeal=JSONObject();private set
    override val ev1Closed get()=closed
    val budgetDropped get()=budget.get()
    init {writer.control(health) {
        check(directory.isDirectory || directory.mkdirs()) {"Cannot create visual log directory"}
        check(diagnosticSegmentFiles(directory).isEmpty()) {"Existing diagnostic run cannot be resumed as new"}
        runManifest.put("diagnosticSchemaVersion",1).put("segmentLimitBytes",segmentLimit).put("dataBudgetBytes",maxBytes).put("controlBudgetBytes",controlBudget).put("totalBudgetBytes",maxBytes+controlBudget)
        directory.resolve("manifest.json").writeText(runManifest.toString(2));refresh();persistHealth(true)
    }}
    @Synchronized fun record(row:JSONObject):Boolean {
        if(closed) {health.drop();return false}
        return try {val decorated=decorate(ev1.decorate("m2b",row))
            if(runManifest.optString("schema")!="ride-diagnostics-v1")RideCaptureRuntime.record(decorated)
            writer.submit(health) {try {append(decorated)}catch(e:Exception){writeDropped.incrementAndGet();throw e}}
        } catch(e:Exception) {health.fail(e);false}
    }
    @Synchronized override fun recordSync(row:JSONObject) {
        if(closed) {health.fail(IllegalStateException("Visual log closed before sync"));return}
        val decorated=decorate(ev1.decorate("m2b",JSONObject(row.toString())))
        writer.control(health) {
            append(decorated,true)
            java.io.RandomAccessFile(directory.resolve(segmentName()),"rw").use {it.fd.sync()};persistHealth(true)
        }
    }
    override fun flush(done:()->Unit) {
        if(closed) {afterSeal(done);return}
        writer.control(health) {try {refresh();persistHealth(true)}catch(e:Exception){health.fail(e)}finally{done()}}
    }
    fun healthTick() {
        if(closed||!tickPending.compareAndSet(false,true))return
        if(!writer.submit(tickHealth) {try {refresh();persistHealth()}finally{tickPending.set(false)}})tickPending.set(false)
    }
    fun captureStopped(reason:String,seal:JSONObject) {captureStopReason=reason;captureSeal=JSONObject(seal.toString())}
    fun counters()=JSONObject(live.toString()).put("writerDropped",health.dropped).put("queueDropped",health.dropped).put("healthTickDropped",tickHealth.dropped).put("writeFailures",health.failures+tickHealth.failures).put("writerErrors",health.failures+tickHealth.failures)
        .put("dropped",health.dropped).put("failures",health.failures+tickHealth.failures).put("budgetDropped",budgetDropped).put("writeDropped",writeDropped.get())
        .put("recordsDropped",budgetDropped+health.dropped+writeDropped.get()).put("recordsWritten",written.get()).put("lastError",(health.lastError ?: tickHealth.lastError) ?: JSONObject.NULL)
        .put("captureStopReason",captureStopReason ?: JSONObject.NULL).put("captureSeal",JSONObject(captureSeal.toString()))
    @Synchronized fun close(reason:String,seal:JSONObject=JSONObject(),done:()->Unit) {
        if(closed) {afterSeal(done);return}
        closed=true
        if(captureStopReason==null)captureStopped(reason,seal)
        writer.control(health) {
            try {
                append(decorate(JSONObject().put("schema","mobile-m2b-visual-v1").put("kind","lifecycle").put("reason",reason)
                    .put("wallTimeMs",System.currentTimeMillis())),true)
                java.io.RandomAccessFile(directory.resolve(segmentName()),"rw").use {it.fd.sync()}
                refresh()
                val ridePending=runManifest.optString("schema")=="ride-diagnostics-v1"
                directory.resolve("health.json").writeText(counters().put("sealed",!ridePending).put("recordingState",if(ridePending)"SEALING" else if(full)"BUDGET_EXHAUSTED" else "SEALED").put("stopReason",reason).toString(2))
                java.io.RandomAccessFile(directory.resolve("health.json"),"rw").use {it.fd.sync()}
                runManifest.put("sealed",!ridePending).put("stopReason",reason).put("segments",org.json.JSONArray(diagnosticSegmentFiles(directory).map {f->
                    JSONObject().put("name",f.name).put("bytes",f.length()).put("sha256",ev1Sha(f))}))
                ev1StableText(directory.resolve("manifest.json"),runManifest.toString(2))
            } catch(e:Exception) {health.fail(e)} finally {
                sealed=true;refresh()
                val waiting=synchronized(completionLock) {completedCallbacks.toList().also {completedCallbacks.clear()}}
                done();waiting.forEach {it()}
            }
        }
        writer.close()
    }
    override fun seal(runId:String,destination:File,expectedRecords:Long,done:(JSONObject)->Unit) {
        fun copy() {
            val result=try {ev1SealLog(directory,runId,destination,expectedRecords,diagnosticSegmentFiles(directory).map {it.name})}
                catch(e:Exception) {health.fail(e);JSONObject().put("error",e.toString())}
            done(result.put("health",counters()))
        }
        if(!closed)close("EV1_STOP",captureSeal,::copy)
        else afterSeal {recoverCopy(::copy)}
    }
    private fun afterSeal(job:()->Unit) {
        val ready=synchronized(completionLock) {if(sealed)true else {completedCallbacks.add(job);false}}
        if(ready)job()
    }
    private fun recoverCopy(job:()->Unit) {
        val worker=BackgroundWriter(1,"visual-closed-export")
        worker.control(health,job);worker.close()
    }
    companion object {
        fun recoverSeal(directory:File,runId:String,destination:File,done:(JSONObject)->Unit) {
            val worker=BackgroundWriter(1,"visual-recover")
            worker.control {
                val result=runCatching {ev1SealLog(directory,runId,destination,-1,diagnosticSegmentFiles(directory).map {it.name})}
                    .getOrElse {JSONObject().put("error",it.toString())}
                done(result.put("health",JSONObject().put("dropped",JSONObject.NULL).put("failures",JSONObject.NULL)
                    .put("budgetDropped",JSONObject.NULL).put("captureSeal",JSONObject.NULL).put("note","UNKNOWN_AFTER_PROCESS_INTERRUPTION")))
            };worker.close()
        }
    }
}

/** 只认本日志的固定分段名称，拒绝任意文件/图片/链接。旧单文件run仍可导出。 */
internal fun diagnosticSegmentFiles(directory:File)=directory.listFiles().orEmpty().filter {
    it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) &&
        (it.name=="observations.jsonl" || it.name.matches(Regex("observations-\\d{3,6}\\.jsonl")))
}.sortedBy {if(it.name=="observations.jsonl") "000000" else it.name.substringAfter("-").substringBefore(".").padStart(6,'0')}
