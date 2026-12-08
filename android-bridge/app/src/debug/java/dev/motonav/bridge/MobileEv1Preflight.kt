package dev.motonav.bridge

data class MobileEv1PreflightInput(
    val accessibilityReady:Boolean, val owner:SourceToken?, val m1Token:SourceToken?, val m2Token:SourceToken?,
    val m1Open:Boolean, val m2Open:Boolean, val m1SeenMs:Long?, val m2SeenMs:Long?, val bridgeSeenMs:Long?,
    val bleStatus:String, val permissionsReady:Boolean, val screenInteractive:Boolean, val locked:Boolean,
    val configValid:Boolean, val buildStamped:Boolean, val m1Output:String, val m2Availability:String,
    val currentPackage:String?, val m1Dropped:Long=0, val m1Failures:Long=0, val m2Dropped:Long=0, val m2Failures:Long=0,
    val projectionAuthorized:Boolean=false,val captureRunning:Boolean=false,val visualOwner:SourceToken?=null,
    val visualToken:VisualCaptureToken?=null,val currentCapture:VisualCaptureToken?=null,val m3Open:Boolean=false,
    val frameProducerMs:Long?=null,val frameClockVerified:Boolean=false,val m3Dropped:Long=0,val m3Failures:Long=0,val m3BudgetDropped:Long=0,
    val captureViewport:VisualRect?=null,val displayViewport:VisualRect?=null)
data class MobileEv1Readiness(val blockers:List<String>,val note:String) {val ready get()=blockers.isEmpty()}

/** 只检查采集条件；调试页前台的待机/不可用状态不代表导航故障。 */
object MobileEv1Preflight {
    fun evaluate(i:MobileEv1PreflightInput,nowMs:Long,requireVisual:Boolean=true):MobileEv1Readiness {
        val blockers=mutableListOf<String>()
        fun fresh(t:Long?)=t!=null && nowMs-t in 0 until 3000
        if(!i.accessibilityReady)blockers.add("辅助功能未就绪：请手动启用已有高德树探针")
        if(i.owner?.source!="mobile")blockers.add("尚未选择高德手机版数据源：请到已有 M1 页面手动准备")
        if(i.owner==null || i.owner!=i.m1Token || !i.m1Open)blockers.add("M1 发布实例或日志写入器不可用")
        if(i.owner==null || i.owner!=i.m2Token || !i.m2Open)blockers.add("M2a 观察器实例或日志写入器不可用")
        if(!fresh(i.m1SeenMs))blockers.add("M1 尚无新鲜观察，或观察已过期")
        if(!fresh(i.m2SeenMs))blockers.add("M2a 尚无新鲜观察，或观察已过期")
        if(!fresh(i.bridgeSeenMs) || !i.bleStatus.startsWith("BLE 就绪"))blockers.add("BLE 未就绪，或 Bridge 状态已过期")
        if(!i.permissionsReady)blockers.add("缺少蓝牙或通知权限；EV1 不会自动修改权限")
        if(!i.screenInteractive || i.locked)blockers.add("手机已息屏或锁屏：EV1 需要高德前台亮屏采集")
        if(!i.configValid)blockers.add("M2a 配置无效")
        if(!i.buildStamped)blockers.add("调试 APK 未写入构建标识")
        if(i.m1Dropped>0 || i.m1Failures>0)blockers.add("M1 日志丢失 ${i.m1Dropped} 条／异常 ${i.m1Failures} 次")
        if(i.m2Dropped>0 || i.m2Failures>0)blockers.add("M2a 日志丢失 ${i.m2Dropped} 条／异常 ${i.m2Failures} 次")
        if(requireVisual) {
            if(!i.projectionAuthorized)blockers.add("屏幕采集尚未授权：点击开始按钮，在系统弹窗确认")
            if(!i.captureRunning)blockers.add("M2b 像素采集未运行")
            if(i.visualOwner!=i.owner || i.visualToken==null || i.visualToken!=i.currentCapture)blockers.add("M2b 发布代次或capture代次不匹配")
            if(!i.m3Open)blockers.add("M2b 日志写入器不可用")
            val viewport=i.captureViewport
            if(viewport==null || viewport.left!=0 || viewport.top!=0 || viewport.width<=0 ||
                viewport.height<=viewport.width || viewport.width.toLong()*viewport.height !in 1..8_000_000 ||
                viewport!=i.displayViewport)
                blockers.add("捕获画面不受支持：需要完整原生纵屏，且采集尺寸与当前显示一致")
            if(!i.frameClockVerified || i.frameProducerMs==null || nowMs-i.frameProducerMs !in 0 until 500)
                blockers.add("尚未取得可信的新鲜捕获帧；只有服务对象不算就绪")
            if(i.m3Dropped>0 || i.m3Failures>0 || i.m3BudgetDropped>0)
                blockers.add("M2b 记录不健康：丢失 ${i.m3Dropped}／异常 ${i.m3Failures}／容量丢失 ${i.m3BudgetDropped}")
        }
        return MobileEv1Readiness(blockers,if(i.currentPackage=="dev.motonav.bridge")
            "M1 当前输出：${ev1Text(i.m1Output)}（调试页在前台时，待机符合预期）\nM2a 当前状态：${ev1Text(i.m2Availability)}（调试页前台不可用符合预期）\n可开始采集只表示采集条件就绪；返回高德后再检查导航是否恢复。"
            else "可开始采集只表示采集条件就绪，不代表 EV1 外出验证通过或导航已送达辅屏。")
    }
}

/** 仅翻译界面显示；原始状态值、日志字段和判定逻辑保持原样。 */
internal fun ev1Text(value:String?):String=when(value) {
    "idle","IDLE"->"待机"
    "nav"->"导航"
    "mobile"->"高德手机版"
    "auto"->"高德车机版"
    "demo"->"演示"
    "available"->"可用"
    "unavailable"->"不可用"
    "unobserved"->"未收到观察"
    "RECOVERING"->"正在恢复上次记录"
    "STARTING"->"正在建立采集记录"
    "ACTIVE"->"采集中"
    "SEALING"->"正在封存，请稍候"
    "SEALED"->"已封存"
    "INCOMPLETE"->"已封存，但记录不完整"
    "ERROR"->"操作异常"
    "none",null->"未选择"
    else->"原始状态：$value"
}
