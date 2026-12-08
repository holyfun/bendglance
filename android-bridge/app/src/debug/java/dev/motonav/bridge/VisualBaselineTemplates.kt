package dev.motonav.bridge
import org.json.JSONObject
import java.util.Base64
import java.security.MessageDigest

data class VisualTemplate(val id:String,val semantic:String,val mask:BooleanArray)
class VisualBaselineTemplates private constructor(val primary:List<VisualTemplate>,val straight:VisualTemplate,
    val configHash:String,val raw:String,val grayCoreLimit:Double) {
    companion object {
        fun parse(raw:String):VisualBaselineTemplates {
            val j=JSONObject(raw);require(j.getString("version")=="m2b0-frozen-v1")
            val c=j.getJSONObject("config")
            val expected=mapOf("iou" to .99,"margin" to .71,"grayCoreLimit" to .0013334815473543798,
                "size" to 64.0,"innerSize" to 56.0,"whiteMin" to 210.0,"chromaMax" to 50.0,
                "whiteRatioMin" to .025,"whiteRatioMax" to .55,"componentMin" to 10.0,"approachGapPx" to 40.0)
            expected.forEach {(key,value)->require(c.getDouble(key)==value) {"Frozen baseline changed: $key"}}
            val roi=c.getJSONArray("roiLTRB");require(roi.length()==4)
            listOf(.045,.048,.19,.12).forEachIndexed {i,x->require(roi.getDouble(i)==x)}
            val arr=j.getJSONArray("templates")
            val templates=(0 until arr.length()).map {i->
                val t=arr.getJSONObject(i);val bytes=Base64.getDecoder().decode(t.getString("maskBase64"))
                require(bytes.size==512 && visualSha(bytes)==t.getString("maskSha256")) {"Template mask integrity"}
                VisualTemplate(t.getString("id"),t.getString("semantic"),BooleanArray(4096) {n-> (bytes[n/8].toInt() and (1 shl (7-n%8)))!=0})
            }
            require(templates.map {it.semantic}.toSet()==setOf("left","right","experimental_straight") && templates.size==3)
            return VisualBaselineTemplates(templates.filter {it.semantic!="experimental_straight"},
                templates.single {it.semantic=="experimental_straight"},visualSha(raw.toByteArray(Charsets.UTF_8)),raw,c.getDouble("grayCoreLimit"))
        }
    }
}
internal fun visualSha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {"%02x".format(it.toInt() and 255)}
