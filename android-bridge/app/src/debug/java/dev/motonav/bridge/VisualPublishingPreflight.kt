package dev.motonav.bridge

/** 只检查本次最终 EV1/capture 身份；调试页自身不具备导航资格是预期行为。 */
object VisualPublishingPreflight {
    fun blocker(phase:String,runOwner:SourceToken?,runCapture:VisualCaptureToken?,owner:SourceToken?,
        inputs:VisualTurnInputs,running:Boolean,frame:VisualFrameInfo?,nowMs:Long):String? {
        if(phase!="ACTIVE")return "请先开始 EV1，并等待状态变为采集中"
        if(owner==null || owner.source!="mobile" || owner!=runOwner || inputs.captureOwner!=owner)
            return "本次高德手机版发布代次不匹配，请重新准备采集"
        val capture=inputs.currentCapture
        if(capture==null || capture!=runCapture || !running)return "本次屏幕采集尚未运行或代次已改变"
        if(frame==null || frame.token!=capture || frame.rawTimestampNs<=0 || frame.producerElapsedMs==null ||
            frame.clockDomain !in setOf("BOTH_CONSERVATIVE_MAX","MONOTONIC_NANO","ELAPSED_REALTIME") ||
            nowMs-frame.producerElapsedMs !in 0 until MobileVisualEligibility.FRAME_MAX_AGE_MS)
            return "请等待本次可信的新鲜捕获帧，再开启实验发布"
        if(frame.width<=0 || frame.height<=frame.width || frame.width.toLong()*frame.height !in 1..8_000_000)
            return "本次捕获尺寸不受支持，需要原生完整纵屏"
        return null
    }
}
