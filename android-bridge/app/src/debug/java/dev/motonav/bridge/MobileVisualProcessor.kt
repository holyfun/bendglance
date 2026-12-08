package dev.motonav.bridge
data class VisualRoi(val rect:VisualRect,val rgb:IntArray)
data class VisualObservation(val turn:VisualTurn,val reason:String,val context:VisualContext,val frame:VisualFrameInfo,
    val initialEligibility:VisualEligibilityDecision,val classification:VisualClassification?=null,
    val roi:VisualRect?=null,val error:String?=null,val processingMs:Long=0)
object MobileVisualProcessor {
    fun prepare(c:VisualContext,f:VisualFrameInfo,now:Long,owner:SourceToken?,token:VisualCaptureToken?,
        roi:()->VisualRoi,classifier:(VisualRoi)->VisualClassification):VisualObservation {
        val gate=MobileVisualEligibility.evaluate(c,f,now,owner,token)
        if(!gate.eligible)return VisualObservation(VisualTurn.UNAVAILABLE,gate.reason,c,f,gate)
        val pixels=try {roi()} catch(e:Exception) {
            return VisualObservation(VisualTurn.UNAVAILABLE,"ROI_EXTRACTION_EXCEPTION",c,f,gate,error=e.toString().take(512))
        }
        return try {
            val result=classifier(pixels)
            VisualObservation(result.turn,result.reason,c,f,gate,result,pixels.rect)
        } catch(e:Exception) {
            VisualObservation(VisualTurn.UNKNOWN,"CLASSIFIER_EXCEPTION",c,f,gate,roi=pixels.rect,error=e.toString().take(512))
        }
    }
    fun finish(p:VisualObservation,c:VisualContext,now:Long,owner:SourceToken?,token:VisualCaptureToken?):VisualObservation {
        if(p.context.owner!=owner)return p.copy(turn=VisualTurn.UNAVAILABLE,reason="SOURCE_GENERATION_MISMATCH")
        if(p.context.startupGuidance!=c.startupGuidance)
            return p.copy(turn=VisualTurn.UNAVAILABLE,reason="STARTUP_GUIDANCE_CHANGED")
        val gate=MobileVisualEligibility.evaluate(c,p.frame,now,owner,token)
        return if(gate.eligible)p else p.copy(turn=VisualTurn.UNAVAILABLE,reason=gate.reason)
    }
}
