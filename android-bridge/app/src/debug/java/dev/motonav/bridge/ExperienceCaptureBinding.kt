package dev.motonav.bridge
object ExperienceCaptureBinding {
    fun current(owner:SourceToken?,capture:VisualCaptureToken?,inputs:VisualTurnInputs,endpointOwner:SourceToken?,
        endpointCapture:VisualCaptureToken?,running:Boolean,productMode:Boolean)=
        productMode && bound(owner,capture,inputs,endpointOwner,endpointCapture,running)

    /** 只判断采集绑定是否成立；不含发布模式门控，供只读预检复用同一组校验。 */
    fun bound(owner:SourceToken?,capture:VisualCaptureToken?,inputs:VisualTurnInputs,endpointOwner:SourceToken?,
        endpointCapture:VisualCaptureToken?,running:Boolean)=
        owner?.source=="mobile"&&capture!=null&&running&&
            inputs.captureOwner==owner&&inputs.currentCapture==capture&&
            endpointOwner==owner&&endpointCapture==capture
}
