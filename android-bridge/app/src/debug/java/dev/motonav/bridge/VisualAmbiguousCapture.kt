package dev.motonav.bridge

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * 仅调试用的「到达段拒绝帧」取证（WB-RIDE-02）。
 *
 * 存在理由：2026-10-20 12:32:26–12:32:53 有 46 帧真实
 * `AMBIGUOUS_EXTRA_WHITE_CONTENT`，人眼确认当时高德显示的是终点旗子，但仓库里
 * 只有 ROI 矩形，没有任何像素，任何旗子识别算法都无从验证。这里只补「缺的那张图」。
 *
 * 硬性边界：
 * - 触发条件是「到达语义成立 + 这一帧的提取没有成功」，**不按拒绝原因名过滤**：
 *   根因本身只是候选解释，下一次旗子可能走另一条拒绝路径，用原因名做第二道锁会让
 *   取证再次空手而归。普通导航帧永远不落盘（到达语义不成立）。
 * - 只写本机应用私有目录，不写仓库、不写外部存储、不存长视频、不存整屏。
 * - 有界：每个 capture 会话最多 [MAX_RECORDS_PER_SESSION] 份、会话总量不超过
 *   [MAX_TOTAL_BYTES]、两份之间至少 [MIN_INTERVAL_MS]；目录另有 [MAX_DIRECTORY_BYTES]
 *   上限，超出后按时间淘汰最旧的取证组。
 * - 不参与任何生产判定：调用点在视觉结论已经算完之后，失败被吞掉，返回值只做诊断。
 */
object VisualAmbiguousCapture {
    const val SCHEMA = "motonav-wb-ride-02-ambiguous-roi-v1"
    /** 2026-10-20 到达段实际出现的拒绝原因。只是最常见的一种，不再是触发条件。 */
    const val REASON = "AMBIGUOUS_EXTRA_WHITE_CONTENT"
    /** 提取成功，没有「缺图」可补。 */
    const val EXTRACTED = "AVAILABLE"
    const val DIR_NAME = "ambiguous-captures"
    /** 12 份 × 2500 ms = 27.5 s，足以铺满 2026-10-20 那个 27.2 s 的到达窗口（含最接近终点的尾部）。 */
    const val MAX_RECORDS_PER_SESSION = 12
    const val MAX_TOTAL_BYTES = 2_000_000L
    const val MAX_DIRECTORY_BYTES = 8_000_000L
    const val MIN_INTERVAL_MS = 2_500L
    const val MAX_PIXELS = 1_000_000

    /** 目的语文案与 m1 侧距离只作为取证上下文；闸门本身只看 [VisualContext.guidanceRoad]。 */
    data class ArrivalEvidence(val road:String,val remainMeters:Int?,val nextMeters:Int?,val turn:String?,
        val m1Marker:String?,val m1ObservationId:String?,val m1AgeMs:Long?,val source:String)

    data class Decision(val allowed:Boolean,val reason:String)

    /** 按 capture 会话（sessionEpoch#generation）隔离的预算；换会话即归零。 */
    class Budget {
        var session:String? = null
        var records:Int = 0
        var bytes:Long = 0L
        var lastAtMs:Long? = null
        fun reset(newSession:String) {session = newSession;records = 0;bytes = 0L;lastAtMs = null}
        fun deny(newSession:String,nowMs:Long):String? {
            if(session != newSession) reset(newSession)
            if(records >= MAX_RECORDS_PER_SESSION) return "RECORD_BUDGET"
            lastAtMs?.let {last->
                if(nowMs < last) return "CLOCK_REVERSED"
                if(nowMs - last < MIN_INTERVAL_MS) return "INTERVAL"
            }
            return null
        }
    }

    private val budget = Budget()

    /** 只给测试用：清空预算，避免用例之间互相影响。 */
    @Synchronized fun resetForTest() {budget.reset("")}

    fun decide(p:VisualObservation,arrival:ArrivalEvidence?,budget:Budget,session:String,nowMs:Long):Decision {
        if(p.turn == VisualTurn.UNAVAILABLE) return Decision(false,"FRAME_NOT_CLASSIFIED")
        if(p.reason == EXTRACTED) return Decision(false,"ALREADY_EXTRACTED")
        if(arrival == null) return Decision(false,"NOT_DESTINATION")
        budget.deny(session,nowMs)?.let {return Decision(false,it)}
        return Decision(true,"ALLOWED")
    }

    /**
     * 目的地证据。闸门取当前帧上下文里已过窗口策略的 target 文案，
     * m1 只用来补 remain/next 等取证字段，不参与放行。m1 与当前文案不一致时标注出来。
     */
    fun arrival(context:VisualContext,m1:JSONObject?,nowMs:Long):ArrivalEvidence? {
        val road = context.guidanceRoad?.trim()?.takeIf {it.isNotEmpty()} ?: return null
        if(!ArrivalSemantics.isDestination(road)) return null
        val nav = m1?.optJSONObject("normalized")?.optJSONObject("nav")
        val observedAt = m1?.optLong("elapsedRealtimeMs",Long.MIN_VALUE)?.takeIf {it != Long.MIN_VALUE}
        return ArrivalEvidence(road,
            nav?.optInt("remain",-1)?.takeIf {it >= 0},
            nav?.optInt("next",-1)?.takeIf {it >= 0},
            nav?.optString("turn","unknown"),
            m1?.optString("marker")?.takeIf {it.isNotEmpty()},
            m1?.optString("observationId")?.takeIf {it.isNotEmpty()},
            observedAt?.let {nowMs - it},
            if(nav != null && ArrivalSemantics.isDestination(nav.optString("road"))) "M1_NORMALIZED_NAV" else "VISUAL_CONTEXT_ONLY")
    }

    private fun sessionKey(token:VisualCaptureToken) = "${token.sessionEpoch}#${token.generation}"

    /**
     * 判定 + 落盘。返回写出的 sidecar（诊断用），任何拒绝或失败都返回 null 且不抛异常。
     * [encode] 仅测试注入；生产传入 null 时使用 [pngBytes]。
     */
    @Synchronized fun maybeRecord(directory:File,p:VisualObservation,roi:VisualRoi?,arrival:ArrivalEvidence?,
        wallTimeMs:Long,nowMs:Long,encode:((IntArray,Int,Int)->ByteArray)? = null):JSONObject? {
        val pixels = roi ?: return null
        val session = sessionKey(p.frame.token)
        if(!decide(p,arrival,budget,session,nowMs).allowed) return null
        val evidence = arrival ?: return null
        // 取证是纯旁路：连 OOM 都不许把采集线程带走。
        return try {write(directory,p,pixels,evidence,wallTimeMs,nowMs,encode)} catch(_:Throwable) {null}
    }

    private fun write(directory:File,p:VisualObservation,pixels:VisualRoi,arrival:ArrivalEvidence,
        wallTimeMs:Long,nowMs:Long,encode:((IntArray,Int,Int)->ByteArray)?):JSONObject? {
        val rect = pixels.rect
        val w = rect.width
        val h = rect.height
        if(w <= 0 || h <= 0 || w.toLong() * h != pixels.rgb.size.toLong() || pixels.rgb.size > MAX_PIXELS) return null
        val started = System.nanoTime()
        val png = (encode?.invoke(pixels.rgb,w,h) ?: pngBytes(pixels.rgb,w,h)).takeIf {it.isNotEmpty()} ?: return null
        if(budget.bytes + png.size > MAX_TOTAL_BYTES) return null
        if(!directory.isDirectory && !directory.mkdirs()) return null
        // 帧身份用 producer 时间戳，不用预测的日志序号：落盘一定在 emit 之前发生，
        // 那时 debugSeq 还不存在，猜一个只会和真实日志行错位。
        val stamp = p.frame.producerElapsedMs ?: nowMs
        val base = "${safeName(p.frame.token.sessionEpoch)}-${p.frame.token.generation}-$stamp"
        val image = File(directory,"$base.png")
        val sidecar = File(directory,"$base.json")
        var wrote = false
        try {
            writeStable(image,png);wrote = true
            val row = sidecar(p,pixels,arrival,wallTimeMs,nowMs,image,png,started)
            writeStable(sidecar,row.toString(2).toByteArray(Charsets.UTF_8))
            budget.records++
            budget.bytes += png.size + sidecar.length()
            budget.lastAtMs = nowMs
            prune(directory)
            return row
        } catch(e:Exception) {
            if(wrote) image.delete()
            sidecar.delete()
            return null
        }
    }

    private fun sidecar(p:VisualObservation,pixels:VisualRoi,arrival:ArrivalEvidence,wallTimeMs:Long,
        nowMs:Long,image:File,png:ByteArray,started:Long):JSONObject {
        val token = p.frame.token
        fun nullable(v:Any?) = v ?: JSONObject.NULL
        return JSONObject().put("schema",SCHEMA).put("kind","arrival_roi")
            .put("reason",p.reason)
            .put("gate",JSONObject().put("name","arrival_destination").put("field","Navigation.road")
                .put("value",arrival.road).put("matched",true).put("rule","EXACT_MATCH"))
            .put("arrival",JSONObject().put("road",arrival.road).put("remainMeters",nullable(arrival.remainMeters))
                .put("nextMeters",nullable(arrival.nextMeters)).put("turn",nullable(arrival.turn))
                .put("m1Marker",nullable(arrival.m1Marker)).put("m1ObservationId",nullable(arrival.m1ObservationId))
                .put("m1AgeMs",nullable(arrival.m1AgeMs)).put("source",arrival.source))
            .put("roi",visualRectJson(pixels.rect))
            .put("frame",JSONObject().put("width",p.frame.width).put("height",p.frame.height)
                .put("rawTimestampNs",if(p.frame.rawTimestampNs > 0) p.frame.rawTimestampNs else JSONObject.NULL)
                .put("producerElapsedMs",nullable(p.frame.producerElapsedMs))
                .put("acquiredElapsedRealtimeMs",p.frame.acquiredElapsedMs).put("clockDomain",p.frame.clockDomain)
                // 帧身份只认 producer 侧时间戳；日志 debugSeq 在落盘时还不存在。
                .put("identity","producerElapsedMs+rawTimestampNs"))
            .put("wallTimeMs",wallTimeMs).put("elapsedRealtimeMs",nowMs)
            .put("sessionEpoch",token.sessionEpoch).put("captureGeneration",token.generation)
            .put("owner",layoutOwner(p.context.owner))
            .put("startupGuidance",p.context.startupGuidance)
            .put("eligibility",JSONObject().put("eligible",p.turn != VisualTurn.UNAVAILABLE).put("rejectReason",p.reason))
            .put("image",JSONObject().put("file",image.name).put("bytes",png.size).put("sha256",sha256(png)))
            .put("bounded",JSONObject().put("recordsInSessionBeforeThis",budget.records)
                .put("maxRecordsPerSession",MAX_RECORDS_PER_SESSION).put("bytesBeforeThis",budget.bytes)
                .put("maxTotalBytes",MAX_TOTAL_BYTES).put("minIntervalMs",MIN_INTERVAL_MS)
                .put("maxDirectoryBytes",MAX_DIRECTORY_BYTES))
            .put("encodeMs",(System.nanoTime() - started) / 1e6)
    }

    /** 目录级保留策略：超过 [MAX_DIRECTORY_BYTES] 时按 mtime 淘汰最旧的整组（png+json）。 */
    private fun prune(directory:File) {
        val groups = directory.listFiles()?.filter {it.isFile && !it.name.endsWith(".tmp")}
            ?.groupBy {it.name.substringBeforeLast('.')} ?: return
        var total = groups.values.sumOf {files->files.sumOf {it.length()}}
        if(total <= MAX_DIRECTORY_BYTES) return
        for(files in groups.values.sortedBy {group->group.minOf {it.lastModified()}}) {
            if(total <= MAX_DIRECTORY_BYTES) return
            val size = files.sumOf {it.length()}
            if(files.all {it.delete()}) total -= size
        }
    }

    private fun safeName(raw:String) = raw.map {if(it.isLetterOrDigit() || it in "._-") it else '_'}.joinToString("")

    private fun writeStable(file:File,bytes:ByteArray) {
        val temp = File(file.parentFile,file.name + ".tmp")
        FileOutputStream(temp).use {out->out.write(bytes);out.fd.sync()}
        if(!temp.renameTo(file)) {temp.delete();error("无法保存 ${file.name}")}
    }

    private fun sha256(bytes:ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") {"%02x".format(it)}

    /** 无损 RGB→PNG（8-bit truecolour）。纯 JDK 实现：不依赖 android.graphics，取证路径可用单测逐像素回读。 */
    internal fun pngBytes(rgb:IntArray,w:Int,h:Int):ByteArray {
        require(w > 0 && h > 0 && w.toLong() * h == rgb.size.toLong()) {"ROI 尺寸不符"}
        val raw = ByteArray(h * (1 + 3 * w))
        var o = 0
        for(y in 0 until h) {
            raw[o++] = 0
            for(x in 0 until w) {
                val c = rgb[y * w + x]
                raw[o++] = (c ushr 16 and 255).toByte();raw[o++] = (c ushr 8 and 255).toByte();raw[o++] = (c and 255).toByte()
            }
        }
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(),0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a))
        val header = ByteArray(13)
        writeInt(header,0,w);writeInt(header,4,h);header[8] = 8;header[9] = 2
        chunk(out,"IHDR",header)
        chunk(out,"IDAT",deflate(raw))
        chunk(out,"IEND",ByteArray(0))
        return out.toByteArray()
    }

    private fun writeInt(target:ByteArray,offset:Int,value:Int) {
        target[offset] = (value ushr 24).toByte();target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte();target[offset + 3] = value.toByte()
    }

    private fun chunk(out:java.io.ByteArrayOutputStream,type:String,data:ByteArray) {
        val length = ByteArray(4);writeInt(length,0,data.size);out.write(length)
        val body = type.toByteArray(Charsets.US_ASCII)
        out.write(body);out.write(data)
        val crc = java.util.zip.CRC32();crc.update(body);crc.update(data)
        val sum = ByteArray(4);writeInt(sum,0,crc.value.toInt());out.write(sum)
    }

    private fun deflate(raw:ByteArray):ByteArray {
        val deflater = java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION)
        try {
            deflater.setInput(raw);deflater.finish()
            val out = java.io.ByteArrayOutputStream();val buffer = ByteArray(8192)
            while(!deflater.finished()) {val n = deflater.deflate(buffer);out.write(buffer,0,n)}
            return out.toByteArray()
        } finally {deflater.end()}
    }
}
