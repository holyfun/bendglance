package dev.motonav.bridge

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.SystemClock
import android.view.WindowManager
import android.util.DisplayMetrics
import org.json.JSONArray
import org.json.JSONObject

/** Window metadata only: never records other applications' text or node trees. */
internal object MobileLayoutWindowContext {
    @Suppress("DEPRECATION")
    fun read(service:AccessibilityService?):JSONObject {
        val result=JSONObject().put("status","UNAVAILABLE").put("provenance","DEVICE_WINDOW_READ")
            .put("readStartedElapsedMs",SystemClock.elapsedRealtime())
        if(service==null)return result.put("reason","COLLECTOR_DISCONNECTED")
        return try {
            val metrics=DisplayMetrics()
            service.getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
            result.put("displayBounds",JSONArray(listOf(0,0,metrics.widthPixels,metrics.heightPixels)))
            val rows=JSONArray();val windows=service.windows
            try {
                if(windows.size>32)return result.put("reason","WINDOW_COUNT_LIMIT")
                for(window in windows) {
                    val rect=Rect();window.getBoundsInScreen(rect)
                    val root=window.root
                    val rootMeta=try {
                        val rootRect=Rect();root?.getBoundsInScreen(rootRect)
                        val packageName=root?.packageName?.toString()
                        // Only expose the per-instance token from our own lock; never retain other apps' text.
                        val lockDescription=if(packageName==service.packageName) root?.contentDescription?.toString()
                            ?.takeIf {it.startsWith(TouchLockWindowLocator.ROOT_DESCRIPTION_PREFIX) && it.length<=128} else null
                        JSONObject().put("packageName",packageName ?: JSONObject.NULL)
                            .put("rootContentDescription",lockDescription ?: JSONObject.NULL)
                            .put("rootPresent",root!=null).put("rootVisible",root?.isVisibleToUser ?: JSONObject.NULL)
                            .put("rootChildCount",root?.childCount ?: JSONObject.NULL)
                            .put("rootBounds",if(root!=null) JSONArray(listOf(rootRect.left,rootRect.top,rootRect.right,rootRect.bottom)) else JSONObject.NULL)
                    } finally {root?.recycle()}
                    rows.put(rootMeta.put("id",window.id)
                        .put("type",window.type).put("layer",window.layer).put("active",window.isActive)
                        .put("focused",window.isFocused).put("pip",window.isInPictureInPictureMode)
                        .put("title",window.title?.toString() ?: JSONObject.NULL)
                        .put("bounds",JSONArray(listOf(rect.left,rect.top,rect.right,rect.bottom))))
                }
            } finally {windows.forEach {it.recycle()} }
            val display=LayoutRect(0.0,0.0,metrics.widthPixels.toDouble(),metrics.heightPixels.toDouble())
            val ownedTouchLock=TouchLockWindowLocator.locate(
                TouchLockOverlay.currentObservation(),rows,display)
            TouchLockOverlay.observeClassification(ownedTouchLock)
            result.put("status","COMPLETE").put("windows",rows)
                .put("ownedTouchLock",ownedTouchLock)
                .put("readEndedElapsedMs",SystemClock.elapsedRealtime())
        } catch(e:RuntimeException) {
            result.put("status","PARTIAL").put("reason",e.javaClass.simpleName)
                .put("readEndedElapsedMs",SystemClock.elapsedRealtime())
        }
    }
}
