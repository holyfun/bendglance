package dev.motonav.bridge

import org.json.JSONObject
import org.json.JSONArray
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Debug raw transport and image identity only. No navigation classification. */
object NotificationProbeCodec {
    const val PACKAGE = "com.autonavi.minimap"
    fun accepts(packageName: String?): Boolean = packageName == PACKAGE
    fun extras(values: Map<String, Any?>, platform: (Any, Int) -> JSONObject? = { _, _ -> null }): JSONObject = JSONObject().apply {
        values.forEach { (key,value) -> put(key,typed(value,platform)) }
    }
    fun typed(value: Any?, platform: (Any, Int) -> JSONObject? = { _, _ -> null }, depth: Int = 0): JSONObject {
        val result = JSONObject().put("type", value?.javaClass?.name ?: JSONObject.NULL)
        if (value == null) return result.put("value", JSONObject.NULL)
        if (depth > 32) return result.put("unavailableReason", "depth_limit_32")
        platform(value,depth)?.let { item -> item.put("type",value.javaClass.name); return item }
        when (value) {
            is CharSequence -> result.put("value",value.toString())
            is Boolean -> result.put("value",value)
            is Number -> if (value.toDouble().isFinite()) result.put("value",value)
                else result.put("value",value.toString()).put("encoding","non_finite_number")
            is Map<*,*> -> result.put("value", JSONObject().apply {
                value.forEach { (key,v) -> put(key.toString(),typed(v,platform,depth+1)) }
            })
            is Iterable<*> -> result.put("value",JSONArray().apply { value.forEach { put(typed(it,platform,depth+1)) } })
            else -> if (value.javaClass.isArray) result.put("value",JSONArray().apply {
                for (i in 0 until java.lang.reflect.Array.getLength(value)) put(typed(java.lang.reflect.Array.get(value,i),platform,depth+1))
            }) else result.put("stringValue",value.toString()).put("unavailableReason","no_safe_encoder")
        }
        return result
    }
    /** SHA256 over big-endian width,height,then unpremultiplied getPixels ARGB ints. */
    fun pixelHash(width: Int, height: Int, argb: IntArray): String {
        require(width > 0 && height > 0 && width.toLong()*height == argb.size.toLong())
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ByteBuffer.allocate(8).putInt(width).putInt(height).array())
        val bytes = ByteBuffer.allocate(4)
        argb.forEach { bytes.clear(); digest.update(bytes.putInt(it).array()) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    fun safeName(value: String): String = value.replace(Regex("[^A-Za-z0-9_-]"),"_").take(80).ifEmpty { "unnamed" }
}
