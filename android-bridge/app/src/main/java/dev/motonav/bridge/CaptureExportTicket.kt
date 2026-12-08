package dev.motonav.bridge

import org.json.JSONObject

/** Serializable export progress survives Activity recreation during service acknowledgement, ZIP work and SAF. */
data class CaptureExportTicket(
    val requestId: String? = null, val captureId: String? = null,
    val filePath: String? = null, val pickerPending: Boolean = false
) {
    fun acknowledge(request: String?, capture: String): CaptureExportTicket =
        if (requestId != null && requestId == request) copy(requestId = null, captureId = capture) else this
    fun prepared(path: String) = copy(captureId = null, filePath = path, pickerPending = true)
    fun pickerOpened() = copy(pickerPending = false)
    fun encode() = JSONObject().put("requestId", requestId ?: JSONObject.NULL)
        .put("captureId", captureId ?: JSONObject.NULL).put("filePath", filePath ?: JSONObject.NULL)
        .put("pickerPending", pickerPending).toString()
    companion object {
        fun decode(json: String): CaptureExportTicket {
            val obj = JSONObject(json)
            fun text(key: String) = if (obj.isNull(key)) null else obj.getString(key)
            return CaptureExportTicket(text("requestId"), text("captureId"), text("filePath"), obj.getBoolean("pickerPending"))
        }
    }
}
