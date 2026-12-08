package dev.motonav.bridge

import org.json.JSONArray
import org.json.JSONObject

internal data class TouchLockWindowObservation(
    val instanceId:String,
    val title:String,
    val windowId:Int,
    val packageName:String,
    val bounds:LayoutRect,
    val liveAttached:Boolean,
    val transparent:Boolean,
    val captureVisible:Boolean,
    val touchBlocking:Boolean
)

/** Pure, fail-closed resolution of one live Debug overlay instance to device window metadata. */
internal object TouchLockWindowLocator {
    // Exact owned instances may appear as APPLICATION, SYSTEM, or ACCESSIBILITY_OVERLAY.
    private val safeObservedTypes=setOf(1,3,4)
    const val ROOT_DESCRIPTION_PREFIX="触控锁；长按屏幕后松手解锁 [instance="
    fun rootDescription(instanceId:String)="$ROOT_DESCRIPTION_PREFIX$instanceId]"

    // On K40 the same identified full-screen view/root can also be reported with a shorter
    // accessibility window at the bottom. Accept that direction only for a full-display root;
    // identity, visibility and the unchanged independent occlusion checks still apply.
    fun compatibleRootWindow(root:LayoutRect,window:LayoutRect,display:LayoutRect):Boolean =
        display.contains(root) && display.contains(window) && window.width>0 && window.height>0 &&
            (window.contains(root) || (root==display && root.contains(window))) &&
            root.left==window.left && root.top==window.top && root.right==window.right

    fun locate(observation:TouchLockWindowObservation?,rows:JSONArray,display:LayoutRect?):JSONObject {
        fun unavailable(reason:String)=JSONObject().put("status","NOT_IDENTIFIED").put("reason",reason)
            .put("instanceId",observation?.instanceId ?: JSONObject.NULL)
        if(observation==null)return unavailable("LIVE_VIEW_UNAVAILABLE")
        if(!observation.liveAttached)return unavailable("VIEW_NOT_ATTACHED")
        if(observation.windowId<0)return unavailable("VIEW_WINDOW_ID_UNAVAILABLE")
        if(observation.instanceId.isBlank() || observation.title!="motonav-touch-lock:${observation.instanceId}")
            return unavailable("VIEW_INSTANCE_IDENTITY_INVALID")
        if(!observation.transparent || !observation.captureVisible || !observation.touchBlocking)
            return unavailable("TOUCH_LOCK_INVARIANTS_UNAVAILABLE")
        if(display==null)return unavailable("WINDOW_VIEWPORT_UNAVAILABLE")
        val bounds=observation.bounds
        if(bounds.width<=0 || bounds.height<=0 || !display.contains(bounds))return unavailable("VIEW_BOUNDS_INVALID")
        val identityMatches=(0 until rows.length()).mapNotNull {rows.optJSONObject(it)}.filter {row->
            val actualTitle=row.layoutString("title")
            val titleMatches=if(actualTitle!=null) actualTitle==observation.title else
                row.layoutString("rootContentDescription")==rootDescription(observation.instanceId) &&
                    LayoutRect.read(row.optJSONArray("rootBounds"))==bounds
            row.optInt("id",-1)==observation.windowId && titleMatches &&
                row.optString("packageName")==observation.packageName &&
                row.optBoolean("rootPresent") && row.optBoolean("rootVisible")
        }
        if(identityMatches.isEmpty())return unavailable("WINDOW_INSTANCE_NOT_FOUND")
        if(identityMatches.size!=1)return JSONObject().put("status","AMBIGUOUS")
            .put("reason","WINDOW_INSTANCE_AMBIGUOUS").put("instanceId",observation.instanceId)
        val row=identityMatches.single()
        if(row.optInt("type",-1) !in safeObservedTypes)return unavailable("OBSERVED_TYPE_NOT_ALLOWED")
        val identityProof=if(row.layoutString("title")==null) "ROOT_DESCRIPTION" else "WINDOW_TITLE"
        val windowBounds=LayoutRect.read(row.optJSONArray("bounds"))
        val geometryMatches=if(identityProof=="ROOT_DESCRIPTION" && windowBounds!=null)
            compatibleRootWindow(bounds,windowBounds,display) else windowBounds==bounds
        if(!geometryMatches)return unavailable("WINDOW_BOUNDS_MISMATCH")
            .put("viewBounds",JSONArray(listOf(bounds.left,bounds.top,bounds.right,bounds.bottom)))
            .put("observedWindowBounds",row.optJSONArray("bounds") ?: JSONObject.NULL)
        return JSONObject(row.toString()).put("status","IDENTIFIED")
            .put("identityProof",identityProof)
            .put("viewBounds",JSONArray(listOf(bounds.left,bounds.top,bounds.right,bounds.bottom)))
            .put("instanceId",observation.instanceId).put("transparent",observation.transparent)
            .put("captureVisible",observation.captureVisible).put("touchBlocking",observation.touchBlocking)
    }
}
