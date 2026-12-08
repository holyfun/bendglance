package dev.motonav.bridge
import java.io.File
import org.json.JSONObject

/** Main-thread UI diagnostics only; independent capture fencing survives Service recreation. */
object MobileVisualRuntime {
    val fence=VisualEpochFence()
    val inputs=VisualTurnInputStore()
    val publishing=VisualTurnPublishing(inputs)
    val windowSignals=VisualWindowSignals()
    @Volatile var status="视觉采集尚未授权";internal set
    @Volatile var latest:JSONObject?=null;internal set
    @Volatile var log:MobileVisualLog?=null;internal set
    @Volatile var directory:File?=null;internal set
    @Volatile var grantNonce:String?=null;internal set
    @Volatile var captureHealth:CaptureHealthSnapshot?=null;internal set
}
