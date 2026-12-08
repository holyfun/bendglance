package dev.motonav.bridge

import org.json.JSONArray
import org.json.JSONObject

/** No field whitelist; preserve the type of each top-level extra, including unrecognized fields. */
object RawBroadcastCodec {
    fun jsonValue(value: Any?, convert: (Any?) -> Any = { jsonValue(it) }): Any = when (value) {
        null -> JSONObject.NULL
        is String, is Number, is Boolean -> value
        is Map<*, *> -> JSONObject().apply { value.forEach { (k, v) -> put(k.toString(), convert(v)) } }
        is Iterable<*> -> JSONArray().apply { value.forEach { put(convert(it)) } }
        else -> if (value.javaClass.isArray) JSONArray().apply {
            for (i in 0 until java.lang.reflect.Array.getLength(value)) put(convert(java.lang.reflect.Array.get(value, i)))
        } else value.toString()
    }
    fun encode(type: Int?, fields: Map<String, Any?>, time: CaptureTime,
               source: String = "amap", readErrors: Map<String, String> = emptyMap(),
               convert: (Any?) -> Any = { jsonValue(it) }): String = CaptureStore.timeJson(time)
        .put("elapsedMs", time.elapsedRealtimeMs).put("source", source).put("readErrors", JSONObject(readErrors))
        .put("keyType", type ?: JSONObject.NULL).put("fields", JSONObject().apply {
            fields.forEach { (key, value) -> put(key, JSONObject().put("type", value?.javaClass?.name ?: "null")
                .put("value", convert(value))) }
        }).toString()
}
object AmapMessages {
    fun shouldNormalize(type: Int?) = type in setOf(10001, 60073, 10019)
    fun shouldDeliver(type: Int?, debug: Boolean) = debug || shouldNormalize(type)
}
