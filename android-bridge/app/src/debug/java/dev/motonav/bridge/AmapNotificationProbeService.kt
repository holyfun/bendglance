package dev.motonav.bridge

import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID

/** Target package is checked before notification contents are inspected or saved. */
class AmapNotificationProbeService : NotificationListenerService() {
    companion object {
        const val TAG="MotoNavNotif"
        @Volatile var active: AmapNotificationProbeService?=null;private set
        @Volatile var latest="通知监听未连接";private set
    }
    private val runId=UUID.randomUUID().toString().take(8)
    private val health=WriteHealth()
    private val writer=BackgroundWriter(8,"amap-notification-writer") { Log.e(TAG,"write failed",it) }
    private lateinit var store: NotificationProbeStore
    private var collecting=false
    private var sequence=0L
    private var seen=0L
    @Volatile private var written=0L
    private var posts=0L;private var removes=0L
    @Volatile private var inspectorErrors=0L
    @Volatile private var bitmapErrors=0L
    val isCollecting get()=collecting
    override fun onCreate() { super.onCreate();store=NotificationProbeStore(File(filesDir,"amap-notification")) }
    override fun onListenerConnected() {
        active=this;latest="通知监听已连接，采集未开启。只检查高德手机版。"
        Log.i(TAG,"connected run=$runId target=${NotificationProbeCodec.PACKAGE}")
    }
    override fun onListenerDisconnected() {
        collecting=false
        if(active===this) active=null
        latest="通知监听断开；重新连接后需再次开始采集"
        checkpoint()
    }
    fun startCapture() {
        collecting=true;controlRecord("capture_start");dumpCurrent("start_current")
    }
    fun stopCapture() {
        collecting=false;controlRecord("capture_stop");checkpoint()
        latest="采集已停止，正在完成写入；可导出 ZIP"
    }
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if(sbn==null || !NotificationProbeCodec.accepts(sbn.packageName) || !collecting) return
        posts++;capture(sbn,"post",null)
    }
    override fun onNotificationRemoved(sbn: StatusBarNotification?,rankingMap: RankingMap?,reason: Int) {
        if(sbn==null || !NotificationProbeCodec.accepts(sbn.packageName) || !collecting) return
        removes++;capture(sbn,"remove_light",reason)
    }
    fun currentCount(): Int? = try { activeNotifications.count { NotificationProbeCodec.accepts(it.packageName) } }
        catch(e: Exception) { latest="无法查询现存通知：${e.message}";null }
    fun dumpCurrent(trigger: String="manual_dump") {
        try {
            val target=activeNotifications.filter { NotificationProbeCodec.accepts(it.packageName) }
            if(target.isEmpty()) { controlRecord("${trigger}_empty");latest="本次没有现存高德通知（不等于导航不提供图标）" }
            else target.forEach { capture(it,trigger,null) }
        } catch(e: Exception) { controlRecord("${trigger}_error",e.toString());latest=e.toString() }
        checkpoint()
    }
    private fun envelope(kind: String): JSONObject {
        val wall=System.currentTimeMillis();val elapsed=SystemClock.elapsedRealtime()
        return JSONObject().put("schema","amap-notification-raw-v1").put("runId",runId).put("eventId","N_${runId}_${++sequence}")
            .put("eventType",kind).put("wallClockMs",wall).put("wallClockUtc",Instant.ofEpochMilli(wall).toString())
            .put("elapsedRealtimeMs",elapsed).put("targetPackage",NotificationProbeCodec.PACKAGE)
    }
    private fun controlRecord(kind: String,message: String?=null) {
        val row=envelope(kind).put("message",message ?: JSONObject.NULL)
        writer.control(health) { store.write(row,emptyMap()) }
    }
    private fun capture(sbn: StatusBarNotification,kind: String,reason: Int?) {
        if(!NotificationProbeCodec.accepts(sbn.packageName)) return
        val row=envelope(kind).put("packageName",sbn.packageName).put("id",sbn.id).put("tag",sbn.tag ?: JSONObject.NULL)
            .put("key",sbn.key).put("groupKey",sbn.groupKey).put("isOngoing",sbn.isOngoing).put("postTime",sbn.postTime)
            .put("removeReason",reason ?: JSONObject.NULL).put("removedPayloadMayBeLight",kind=="remove_light")
        val id=row.getString("eventId");seen++
        val inspection=try { NotificationProbeInspector(this,id).inspect(sbn.notification) }
            catch(e: Exception) { inspectorErrors++;row.put("captureError",e.toString());writer.submit(health) { store.write(row,emptyMap());written++;store.health(healthJson()) };return }
        row.put("notification",inspection.notification).put("imageViewCount",inspection.imageViewCount)
            .put("inspectionErrors",org.json.JSONArray(inspection.errors)).put("bitmapAssetCount",inspection.images.size)
        inspectorErrors+=inspection.errors.size
        val accepted=writer.submit(health) {
            val files=encodeProbeImages(inspection.images,id).toMutableMap()
            bitmapErrors+=inspection.images.count { it.metadata.optString("status")!="exported" }
            inspection.remoteViews.forEach { (file,data) -> files[file]=data.toString(2).toByteArray() }
            store.write(row,files);written++;store.health(healthJson())
            val keys=inspection.notification.getJSONObject("extras").keys().asSequence().toList()
            val bits=inspection.images.joinToString("\n") { a ->
                "${a.metadata.optInt("width")}×${a.metadata.optInt("height")} ${a.metadata.optString("pixelHash","--").take(20)} ${a.metadata.optString("source")}" }
            latest="$kind $id\n高德记录=$seen 已写入=$written id=${sbn.id}\nextras=${keys.joinToString()}\nImageView=${inspection.imageViewCount}\n$bits\n丢失=${health.dropped} 写入错误=${health.failures}"
        }
        if(!accepted) { inspection.images.forEach { it.bitmap.recycle() };latest="写入队列满，已计丢失=${health.dropped}";checkpoint() }
        Log.i(TAG,"$kind id=$id wall=${row.getLong("wallClockMs")} elapsed=${row.getLong("elapsedRealtimeMs")} sbnId=${sbn.id} images=${inspection.imageViewCount} accepted=$accepted")
    }
    private fun healthJson()=JSONObject().put("runId",runId).put("capturing",collecting).put("recordsSeen",seen)
        .put("recordsWritten",written).put("posts",posts).put("removes",removes).put("dropped",health.dropped)
        .put("writeFailures",health.failures).put("lastError",health.lastError ?: JSONObject.NULL)
        .put("inspectionErrors",inspectorErrors).put("bitmapExportErrors",bitmapErrors)
        .put("wallClockMs",System.currentTimeMillis()).put("elapsedRealtimeMs",SystemClock.elapsedRealtime())
    private fun checkpoint() { writer.control(health) { store.health(healthJson()) } }
    /** FIFO barrier guarantees no simultaneous appends while the archive is read. */
    fun exportZip(callback: (File?,String?)->Unit) {
        writer.control(health) {
            try {
                store.health(healthJson())
                val zip=File(cacheDir,"amap-notification_${System.currentTimeMillis()}.zip")
                store.export(zip);callback(zip,null)
            } catch(e: Exception) { callback(null,e.toString()) }
        }
    }
    override fun onDestroy() {
        collecting=false
        if(active===this) active=null
        checkpoint();writer.close();super.onDestroy()
    }
}
