package dev.motonav.bridge
import java.util.UUID

/** Only authorization intent coordination; it never starts navigation or changes source. */
class MobileEv1StartCoordinator {
    data class Request(val nonce:String,val owner:SourceToken)
    var pending:Request?=null;private set
    var awaitingCapture=false;private set
    fun request(owner:SourceToken):Request {
        check(pending==null) {"系统授权或采集准备正在进行"};require(owner.source=="mobile")
        return Request(UUID.randomUUID().toString(),owner).also {pending=it;awaitingCapture=false}
    }
    fun acceptGrant(nonce:String,owner:SourceToken?,approved:Boolean):Boolean {
        val p=pending ?: return false
        if(p.nonce!=nonce)return false
        if(!approved || p.owner!=owner) {cancel();return false}
        awaitingCapture=true;return true
    }
    fun claimCapture(nonce:String?,owner:SourceToken?,ready:Boolean):Boolean {
        val p=pending ?: return false
        if(p.owner!=owner) {cancel();return false}
        if(!awaitingCapture || p.nonce!=nonce || !ready)return false
        cancel();return true
    }
    fun reusableCapture(ready:Boolean,required:String,actual:String)=ready&&required==actual
    fun cancel() {pending=null;awaitingCapture=false}
}
