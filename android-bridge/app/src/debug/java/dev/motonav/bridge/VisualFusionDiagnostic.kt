package dev.motonav.bridge
import org.json.JSONObject

/** 只呈现已记录的结果；不调用 Core/frame 或 UI reader，不计算新的融合结果。 */
internal fun visualFusionDiagnostic(publication:JSONObject?,visual:JSONObject?,nowMs:Long):String {
    fun turn(value:String?)=when(value?.lowercase()) {"left"->"左转";"right"->"右转";"unknown"->"未知";"unavailable"->"不可用";null->"尚无记录";else->value}
    val score=visual?.optJSONObject("top1")?.opt("score") ?: "--"
    val raw="最新视觉：${turn(visual?.optString("classification"))}／score=$score／margin=${visual?.opt("margin") ?: "--"}\n"
    val d=publication?.optJSONObject("visualFusion") ?: return raw+"尚无融合发布记录"
    val age=nowMs-publication.optLong("elapsedRealtimeMs")
    return raw+"基础动作：${turn(d.optString("baseTurn"))}／融合动作：${turn(d.optString("finalTurn"))}\n"+
        "实际采用视觉：${if(d.optBoolean("usedVisual"))"是" else "否"}／融合原因代码：${d.optString("reason")}\n"+
        "该记录score=${d.opt("score")}／margin=${d.opt("margin")}／记录年龄：${age}ms"+
        (if(age !in 0 until 750)"（历史记录，不能代表当前输出）" else "")+"\n"+
        "来源：${publication.optString("origin")}／${publication.optString("delivery")}（不是实屏确认）\n"+
        "发布session：${publication.optString("session")}／seq：${publication.opt("seq")}"
}
