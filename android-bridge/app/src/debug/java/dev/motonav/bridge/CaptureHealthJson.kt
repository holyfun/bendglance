package dev.motonav.bridge
import org.json.JSONObject

fun captureHealthJson(h:CaptureHealthSnapshot)=JSONObject()
    .put("captureGeneration",h.captureGeneration).put("viewportGeneration",h.viewportGeneration).put("state",h.state.name)
    .put("projectionActive",h.projectionActive).put("virtualDisplayActive",h.virtualDisplayActive)
    .put("imageAvailableCallbackCount",h.imageAvailableCallbackCount).put("lastImageAvailableAt",h.lastImageAvailableAt ?: JSONObject.NULL)
    .put("imageAcquireSuccessCount",h.imageAcquireSuccessCount).put("lastImageAcquiredAt",h.lastImageAcquiredAt ?: JSONObject.NULL)
    .put("frameProducedCount",h.frameProducedCount).put("lastFrameProducedAt",h.lastFrameProducedAt ?: JSONObject.NULL)
    .put("frameProcessedCount",h.frameProcessedCount).put("lastFrameProcessedAt",h.lastFrameProcessedAt ?: JSONObject.NULL)
    .put("lastProducerAt",h.lastProducerAt ?: JSONObject.NULL).put("minimumFrameAt",h.minimumFrameAt)
    .put("lastCaptureFailureReason",h.lastCaptureFailureReason ?: JSONObject.NULL).put("recoveryAttemptCount",h.recoveryAttemptCount)
