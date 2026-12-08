package dev.motonav.bridge

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/** Provider read: owns one freshly acquired AMap root; caller always recycles it.
 * Run on the serialized evidence worker, never on the BLE/main queue. */
internal object CurrentAmapWindowReader {
    data class Read(val root:AccessibilityNodeInfo?,val source:String,val activePackage:String?,val context:JSONObject)
    @Suppress("DEPRECATION")
    fun read(service:AccessibilityService):Read {
        val context=MobileLayoutWindowContext.read(service)
        val active=service.rootInActiveWindow
        val activePackage=active?.packageName?.toString()
        if(activePackage==AmapProbeCodec.PACKAGE)return Read(active,"activeWindow",activePackage,context)
        active?.recycle()
        if(context.optString("status")!="COMPLETE")return Read(null,"none",activePackage,context)
        val rows=context.optJSONArray("windows") ?: return Read(null,"none",activePackage,context)
        val viewport=LayoutRect.read(context.optJSONArray("displayBounds"))
        val matches=(0 until rows.length()).mapNotNull {rows.optJSONObject(it)}.filter {
            it.layoutString("packageName")==AmapProbeCodec.PACKAGE && it.optInt("type")==1 && !it.optBoolean("pip",true) &&
                LayoutRect.read(it.optJSONArray("bounds"))==viewport
        }
        val id=matches.singleOrNull()?.optInt("id") ?: return Read(null,"none",activePackage,context)
        var selected:AccessibilityNodeInfo?=null
        val windows=service.windows
        try {
            for(window in windows)if(window.id==id) {
                val root=window.root
                if(selected==null && root?.packageName?.toString()==AmapProbeCodec.PACKAGE && root.windowId==id)selected=root
                else root?.recycle()
            }
        } finally {windows.forEach {it.recycle()}}
        return Read(selected,if(selected!=null)"interactiveWindow:$id" else "none",activePackage,context)
    }
}
