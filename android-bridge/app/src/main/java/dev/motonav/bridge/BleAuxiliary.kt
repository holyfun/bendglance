package dev.motonav.bridge
import java.util.UUID
/** Optional transport endpoint; absent in normal production usage. No image logic lives here. */
interface BleAuxiliary {
 val writeUuid:UUID
 val notifyUuid:UUID
 val requestedMtu:Int get()=247
 val preferLowLatencyConnection:Boolean get()=false
 fun diagnostic(event:String,values:Map<String,Any>) {}
 fun shouldTransmitNav(frame:ByteArray,elapsedMs:Long):Boolean=true
 /** A pending same-session NAV frame may yield one slot to an active asset transfer. */
 fun canYieldNav(frame:ByteArray):Boolean=false
 fun ready(mtu:Int,wake:()->Unit,requestNav:()->Unit)
 fun next(urgentOnly:Boolean):ByteArray?
 /** Transport fairness only; hard CLEAR remains urgent even when renewal must yield. */
 fun next(urgentOnly:Boolean,allowRenewal:Boolean):ByteArray?=next(urgentOnly)
 fun beforeWrite(bytes:ByteArray):Boolean=true
 fun writeResult(bytes:ByteArray,success:Boolean)
 fun notification(bytes:ByteArray)
 fun navSent(bytes:ByteArray)
 fun disconnected(reason:String)
}
