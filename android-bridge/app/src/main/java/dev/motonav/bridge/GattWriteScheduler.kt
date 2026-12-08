package dev.motonav.bridge

data class GattWrite(val nav:Boolean,val bytes:ByteArray)
/** A single write slot. Each completion reselects priority; source is read only at transmission. */
class GattWriteScheduler {
 private var wanted=false;private var fragments:List<ByteArray>?=null;private var index=0
 private var auxiliaryCompletedSinceNav=false
 private var assetTurnAvailable=false
 private var deferredNav:ByteArray?=null
 var inFlight:GattWrite?=null;private set
 /** A pending NAV gets one chunk after an auxiliary completion; CLEAR never uses this credit. */
 val allowRenewal get()=!navQueued || !auxiliaryCompletedSinceNav
 fun requestNav(){wanted=true;deferredNav=null}
 fun reset(){wanted=false;fragments=null;index=0;inFlight=null;auxiliaryCompletedSinceNav=false
  assetTurnAvailable=false;deferredNav=null}
 fun next(mtu:Int,source:()->ByteArray,aux:(Boolean)->ByteArray?,acceptNav:(ByteArray)->Boolean={true},
          yieldNavToAuxiliary:(ByteArray)->Boolean={false}):GattWrite?{
  if(inFlight!=null)return null
  aux(true)?.let{return selectAuxiliary(it)}
  if(fragments==null&&wanted){
   val frame=deferredNav ?: source()
   require(frame.size<=4097&&frame.lastOrNull()==10.toByte())
   // At most one asset write between whole NAV frames. Leave the pending NAV
   // replaceable by a newer request, including exit, before sending its first fragment.
   if(assetTurnAvailable && yieldNavToAuxiliary(frame)){
    aux(false)?.let { bytes->
     deferredNav=frame
     return selectAuxiliary(bytes)
    }
   }
   deferredNav=null
   wanted=false
   if(acceptNav(frame)){fragments=SnapshotCodec.chunks(frame,mtu);index=0}
  }
  val packet=fragments?.getOrNull(index)?.let{GattWrite(true,it)} ?: aux(false)?.let{GattWrite(false,it)}
  inFlight=packet;return packet
 }
 private fun selectAuxiliary(bytes:ByteArray):GattWrite {
  assetTurnAvailable=false
  return GattWrite(false,bytes).also {inFlight=it}
 }
 fun complete(success:Boolean){val p=inFlight?:return;inFlight=null
  if(!p.nav)assetTurnAvailable=false
  if(success)auxiliaryCompletedSinceNav=!p.nav
  if(p.nav&&success){index++;if(index>=fragments!!.size){fragments=null;index=0;assetTurnAvailable=true}}
 }
 val navInProgress get()=fragments!=null
 val navQueued get()=wanted||fragments!=null
}
