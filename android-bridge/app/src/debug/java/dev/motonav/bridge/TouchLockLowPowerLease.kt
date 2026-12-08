package dev.motonav.bridge

internal enum class TouchLockLowPowerEffect { NONE, ENABLE, DISABLE }

internal class TouchLockLowPowerLease {
    private var owned=false
    private var shutdownDone=false
    val owns:Boolean get()=owned

    fun acquire(alreadyEngaged:Boolean):TouchLockLowPowerEffect {
        shutdownDone=false
        if(alreadyEngaged) {owned=false;return TouchLockLowPowerEffect.NONE}
        if(owned)return TouchLockLowPowerEffect.NONE
        owned=true
        return TouchLockLowPowerEffect.ENABLE
    }

    fun release():TouchLockLowPowerEffect {
        if(!owned)return TouchLockLowPowerEffect.NONE
        owned=false
        return TouchLockLowPowerEffect.DISABLE
    }

    /** Navigation exit and abnormal stop must remove WB04 even when it predated the lock. */
    fun shutdown():TouchLockLowPowerEffect {
        if(shutdownDone)return TouchLockLowPowerEffect.NONE
        shutdownDone=true;owned=false
        return TouchLockLowPowerEffect.DISABLE
    }
}
