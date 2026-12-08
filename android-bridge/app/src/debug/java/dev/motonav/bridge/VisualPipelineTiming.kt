package dev.motonav.bridge

import org.json.JSONObject

/** Passive per-frame monotonic timing. Never participates in eligibility or lifetime. */
class VisualPipelineTiming(private val acquiredMs:Long) {
    private val points=mutableMapOf<String,Long>()
    fun mark(name:String,atMs:Long) { points[name]=atMs }
    fun json(emittedMs:Long):JSONObject {
        fun duration(from:Long?,to:Long?):Any =
            if(from!=null && to!=null && to>=from)to-from else JSONObject.NULL
        return JSONObject()
            .put("initialMainQueueMs",duration(acquiredMs,points["initialMainStart"]))
            .put("initialContextMs",duration(points["initialMainStart"],points["initialContextEnd"]))
            .put("workerQueueMs",duration(points["initialContextEnd"],points["workerStart"]))
            .put("workerMs",duration(points["workerStart"],points["workerEnd"]))
            .put("finalMainQueueMs",duration(points["workerEnd"],points["finalMainStart"]))
            .put("finalContextMs",duration(points["finalMainStart"],points["finalContextEnd"]))
            .put("selectedFrameWaitMs",duration(points["selectedAcquire"],points["workerStart"]))
            .put("selectedFrameToEmitMs",duration(points["selectedAcquire"],emittedMs))
            .put("acquireToEmitMs",duration(acquiredMs,emittedMs))
    }
}
