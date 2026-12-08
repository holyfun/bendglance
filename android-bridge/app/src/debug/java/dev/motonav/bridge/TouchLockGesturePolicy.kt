package dev.motonav.bridge

internal data class TouchLockGestureState(
    val tracking:Boolean=false,
    val unlockArmed:Boolean=false,
    val unlockCanceled:Boolean=false,
    val downAtMs:Long?=null,
    val downX:Float=0f,
    val downY:Float=0f
)

internal enum class TouchLockGestureEffect { CONSUME, CONSUME_AND_KEEP_LOCKED, CONSUME_AND_RELEASE }
internal data class TouchLockGestureResult(val state:TouchLockGestureState,val effect:TouchLockGestureEffect)

internal object TouchLockGesturePolicy {
    fun down(@Suppress("UNUSED_PARAMETER") current:TouchLockGestureState,atMs:Long,x:Float=0f,y:Float=0f)=
        TouchLockGestureResult(TouchLockGestureState(tracking=true,downAtMs=atMs,downX=x,downY=y),
            TouchLockGestureEffect.CONSUME)

    fun move(current:TouchLockGestureState,x:Float=0f,y:Float=0f,touchSlop:Float=0f):TouchLockGestureResult {
        if(!current.tracking || current.unlockCanceled)return TouchLockGestureResult(current,TouchLockGestureEffect.CONSUME)
        val dx=x-current.downX;val dy=y-current.downY;val slop=touchSlop.coerceAtLeast(0f)
        val outside=dx*dx+dy*dy>slop*slop
        return TouchLockGestureResult(if(outside)current.copy(unlockArmed=false,unlockCanceled=true) else current,
            TouchLockGestureEffect.CONSUME)
    }

    fun additionalPointer(current:TouchLockGestureState)=TouchLockGestureResult(
        if(current.tracking)current.copy(unlockArmed=false,unlockCanceled=true) else current,
        TouchLockGestureEffect.CONSUME)

    fun longPress(current:TouchLockGestureState)=TouchLockGestureResult(
        if(current.tracking && !current.unlockCanceled)current.copy(unlockArmed=true) else current,
        TouchLockGestureEffect.CONSUME)

    fun up(current:TouchLockGestureState):TouchLockGestureResult {
        val release=current.tracking && current.unlockArmed && !current.unlockCanceled
        return TouchLockGestureResult(TouchLockGestureState(),if(release)
            TouchLockGestureEffect.CONSUME_AND_RELEASE else TouchLockGestureEffect.CONSUME_AND_KEEP_LOCKED)
    }

    fun cancel(@Suppress("UNUSED_PARAMETER") current:TouchLockGestureState)=TouchLockGestureResult(
        TouchLockGestureState(),TouchLockGestureEffect.CONSUME_AND_KEEP_LOCKED)
}
