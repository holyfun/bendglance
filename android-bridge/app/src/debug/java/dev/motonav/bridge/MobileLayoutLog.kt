package dev.motonav.bridge

import org.json.JSONObject
import java.io.File

/** Two bounded files and one bounded process queue, separate from M1 and Blackbox. */
class MobileLayoutLog(private val directory:File,private val maxBytes:Long=10L*1024*1024,
    private val writer:BackgroundWriter=sharedWriter,private val sink:(String)->Unit={},
    private val ev1:MobileEv1Evidence=MobileEv1Evidence.shared) : MobileEv1Log {
    companion object {
        private val sharedWriter by lazy { BackgroundWriter(64,"mobile-m2a-log") }
        internal fun recoverSeal(directory:File,runId:String,destination:File,done:(JSONObject)->Unit) =
            sharedWriter.control {done(ev1RecoverySeal(directory,runId,destination))}
    }
    override val health=WriteHealth()
    override val ev1Closed get()=closed
    private var closed=false
    fun record(row:JSONObject)=record(row,false)
    private fun record(row:JSONObject,critical:Boolean) {
        if(closed && !critical) {health.drop();return}
        try {
            val line=ev1.decorate("m2a",JSONObject(row.toString())).put("writerDroppedBeforeAdmission",health.dropped)
                .put("writerFailuresBeforeAdmission",health.failures).toString()+"\n"
            val bytes=line.toByteArray(Charsets.UTF_8)
            val write = {
                check(bytes.size<=maxBytes) {"Debug record exceeds limit"}
                check(directory.isDirectory || directory.mkdirs()) {"Cannot create M2a log directory"}
                val file=File(directory,"decisions.jsonl")
                if(file.length()+bytes.size>maxBytes) {
                    val previous=File(directory,"decisions.previous.jsonl")
                    check(!previous.exists() || previous.delete()) {"Cannot remove previous M2a log"}
                    check(file.renameTo(previous)) {"Cannot rotate M2a log"}
                }
                file.appendBytes(bytes)
                if(critical)java.io.RandomAccessFile(file,"rw").use {it.fd.sync()}
            }
            if(critical)writer.control(health,write) else writer.submit(health,write)
            sink(line.trimEnd())
        } catch(e:Exception) {health.fail(e)}
    }
    fun failure(e:Exception) {health.fail(e)}
    override fun recordSync(row:JSONObject)=record(row,true)
    override fun flush(done:()->Unit)=writer.control(health,done)
    override fun seal(runId:String,destination:File,expectedRecords:Long,done:(JSONObject)->Unit) {
        try {writer.control(health) {
            val result=try {ev1SealLog(directory,runId,destination,expectedRecords)}
                catch(e:Exception) {health.fail(e);JSONObject().put("error",e.toString())}
            done(result.put("health",ev1Health(health)))
        }} catch(e:Exception) {health.fail(e);done(JSONObject().put("error",e.toString()).put("health",ev1Health(health)))}
    }
    fun close() {
        if(closed)return
        closed=true
        writer.control(health) {
            check(directory.isDirectory || directory.mkdirs())
            File(directory,"health.json").writeText(JSONObject().put("dropped",health.dropped)
                .put("failures",health.failures).put("lastError",health.lastError ?: JSONObject.NULL).toString())
        }
        // Shared queue remains alive, so source close/new-source writes stay FIFO.
        // A caller-injected test writer is owned by that caller.
    }
}

/** Primary callback retains its original exception behavior; only Debug failures are isolated. */
object MobileLayoutDelivery {
    fun forward(tree:JSONObject,primary:(JSONObject)->Unit,observe:(JSONObject)->Unit,onFailure:(Exception)->Unit) {
        primary(tree)
        try {
            // The worker already captured these windows with this tree. Never query the
            // provider again on the main delivery/BLE thread, or refresh their timestamp.
            val copy=JSONObject(tree.toString())
            copy.put("m2aWindowContext",copy.optJSONObject("windowContext") ?: JSONObject()
                .put("status","UNAVAILABLE").put("reason","NO_CAPTURED_WINDOW_CONTEXT"))
            observe(copy)
        } catch(e:Exception) {onFailure(e)}
    }
}
