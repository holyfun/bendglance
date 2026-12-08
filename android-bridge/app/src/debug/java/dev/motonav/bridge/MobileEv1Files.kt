package dev.motonav.bridge

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

interface MobileEv1Log {
    val health:WriteHealth
    val ev1Closed:Boolean
    fun recordSync(row:JSONObject)
    fun flush(done:()->Unit)
    fun seal(runId:String,destination:File,expectedRecords:Long,done:(JSONObject)->Unit)
}
internal fun ev1Health(health:WriteHealth)=JSONObject().put("dropped",health.dropped).put("failures",health.failures)
    .put("lastError",health.lastError ?: JSONObject.NULL)
internal fun ev1StableText(file:File,text:String) {
    check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs()) {"无法创建 EV1 目录"}
    val temp=File(file.parentFile,file.name+".tmp")
    FileOutputStream(temp).use {out->out.write(text.toByteArray(Charsets.UTF_8));out.fd.sync()}
    check(temp.renameTo(file)) {"无法保存 EV1 文件 ${file.name}"}
}
internal fun ev1Sha(file:File):String {
    val digest=MessageDigest.getInstance("SHA-256")
    file.inputStream().use {input->val buffer=ByteArray(8192);while(true) {val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)}}
    return digest.digest().joinToString("") {"%02x".format(it)}
}
/** 在对应日志的后台写入队列中执行；排在 SYNC_END 之后，不占用广播接收或主线程。 */
internal fun ev1SealLog(directory:File,runId:String,destination:File,expectedRecords:Long,
                        inputNames:List<String> = listOf("decisions.previous.jsonl","decisions.jsonl")):JSONObject {
    check(destination.parentFile!!.isDirectory || destination.parentFile!!.mkdirs())
    val sequences=mutableSetOf<Long>();var count=0L;var malformed=0;var start=false;var end=false
    FileOutputStream(destination).use {output->
        for(name in inputNames) {
            val file=File(directory,name);if(!file.isFile)continue
            file.useLines(Charsets.UTF_8) {lines->lines.forEach {line->
                val row=try {JSONObject(line)} catch(_:Exception) {malformed++;null}
                if(row?.optString("runId")==runId) {
                    output.write((line+"\n").toByteArray(Charsets.UTF_8));count++
                    sequences.add(row.optLong("ev1RecordSeq",-1))
                    if(row.optString("event")=="SYNC_START")start=true
                    if(row.optString("event")=="SYNC_END")end=true
                }
            }}
        }
        output.fd.sync()
    }
    return JSONObject().put("path",destination.name).put("bytes",destination.length()).put("sha256",ev1Sha(destination))
        .put("retainedRecords",count).put("expectedRecords",if(expectedRecords<0)JSONObject.NULL else expectedRecords)
        .put("missingRecords",if(expectedRecords<0)JSONObject.NULL else (expectedRecords-sequences.count {it in 1..expectedRecords}).coerceAtLeast(0))
        .put("duplicateRecords",count-sequences.size).put("malformedSourceLines",malformed)
        .put("syncStartPresent",start).put("syncEndPresent",end)
}
internal fun ev1RecoverySeal(directory:File,runId:String,destination:File):JSONObject {
    val h=JSONObject().put("dropped",JSONObject.NULL).put("failures",JSONObject.NULL)
        .put("note","UNKNOWN_AFTER_PROCESS_INTERRUPTION；进程中断后的最终计数未知，新进程计数不能代表旧记录")
    val result=try {ev1SealLog(directory,runId,destination,-1)}
        catch(e:Exception) {JSONObject().put("error",e.toString())}
    return result.put("health",h)
}
internal fun ev1FinalSnapshotValid(directory:File,manifest:JSONObject):Boolean = runCatching {
    if(manifest.optString("status") !in setOf("SEALED","INCOMPLETE"))return@runCatching false
    val health=File(directory,"health.json")
    if(!health.isFile || JSONObject(health.readText(Charsets.UTF_8)).toString()!=manifest.getJSONObject("health").toString())return@runCatching false
    val streams=listOf("m1" to "m1-decisions.jsonl","m2a" to "m2a-decisions.jsonl")+
        if(manifest.optString("schema")=="mobile-ev1-v2")listOf("m2b" to "m2b-observations.jsonl") else emptyList()
    if(manifest.optString("schema") !in setOf("mobile-ev1-v1","mobile-ev1-v2"))return@runCatching false
    for((key,name) in streams) {
        val row=manifest.getJSONObject("logs").getJSONObject(key)
        if(row.has("error"))continue
        val file=File(directory,name)
        if(row.optString("path")!=name || !file.isFile || file.length()!=row.getLong("bytes") || ev1Sha(file)!=row.getString("sha256"))return@runCatching false
    }
    true
}.getOrDefault(false)
