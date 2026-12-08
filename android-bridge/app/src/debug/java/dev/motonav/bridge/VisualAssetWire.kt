package dev.motonav.bridge
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

class VisualBitmapAsset(val size:Int,bytes:ByteArray){
 private val data=bytes.copyOf()
 init{require(size in setOf(64,80,100)&&data.size==size*size/4)}
 val bytes get()=data.copyOf()
 val hash=visualSha(byteArrayOf(size.toByte(),size.toByte(),2)+data)
 val crc=VisualAssetWire.crc(data)
}
object VisualAssetWire {
 const val OPEN=1;const val BEGIN=2;const val CHUNK=3;const val END=4;const val CLEAR=5;const val KEEP=6;const val ACK=7
 const val DEFINE_V2=8
 const val TYPE_MANEUVER=1;const val TYPE_LARGE=2
 const val FORMAT_RAW_2BPP=2;const val FORMAT_PACKBITS_PALETTE=0x12
 /** 1x1 probe: one literal run (0x00 -> one byte) so a 1-byte image decodes cleanly. */
 val PROBE_PAYLOAD=byteArrayOf(0x00,0x0f)
 fun crc(b:ByteArray)=CRC32().apply{update(b)}.value
 private fun packet(op:Int,s:Long,vararg fields:Pair<Long,Int>):ByteArray{
  require(s in 1..0xffffffffL);val b=ByteArrayOutputStream();b.write(0xc2);b.write(op)
  for((v,n) in listOf(s to 4)+fields){require(v>=0 && (n==4&&v<=0xffffffffL || n<4&&v<(1L shl (8*n))))
   repeat(n){b.write((v ushr (8*it)).toInt() and 255)}};return b.toByteArray()
 }
 fun stride(mtu:Int):Int{val n=minOf(233,mtu-3-11);require(n>=1);return n}
 fun open(s:Long,navCrc:Long,seq:Long)=packet(OPEN,s,navCrc to 4,seq to 4)
 fun begin(s:Long,t:Int,id:Int,a:VisualBitmapAsset,mtu:Int)=packet(BEGIN,s,t.toLong() to 2,id.toLong() to 2,a.size.toLong() to 1,a.size.toLong() to 1,2L to 1,stride(mtu).toLong() to 1,a.bytes.size.toLong() to 2,a.crc to 4)
 fun chunks(s:Long,t:Int,b:ByteArray,mtu:Int):List<ByteArray> = chunksWith(s,t,b,stride(mtu))
 fun chunksWith(s:Long,t:Int,b:ByteArray,chunkStride:Int):List<ByteArray>{require(chunkStride>=1)
  return b.asList().chunked(chunkStride).mapIndexed{i,c->packet(CHUNK,s,t.toLong() to 2,i.toLong() to 2,c.size.toLong() to 1)+c.toByteArray()}}
 fun end(s:Long,t:Int,id:Int)=packet(END,s,t.toLong() to 2,id.toLong() to 2)
 /**
  * op=8 DEFINE_V2, 34 bytes for the palette format. Field order matches the
  * receiver's defineV2() exactly; chunkStride is capped by both the MTU window
  * and the payload, because the receiver rejects stride > payloadBytes.
  */
 fun defineV2(s:Long,t:Int,id:Int,a:LargeGuidanceAsset,mtu:Int):ByteArray{
  val chunkStride=minOf(stride(mtu),a.bytes.size)
  return defineV2Raw(s,t,id,a.width,a.height,chunkStride,a.uncompressed,a.bytes,a.crc,a.palette)}
 fun defineV2Raw(s:Long,t:Int,id:Int,w:Int,h:Int,chunkStride:Int,uncompressed:Int,
   payload:ByteArray,crc:Long,palette:IntArray):ByteArray{
  val head=packet(DEFINE_V2,s,t.toLong() to 2,id.toLong() to 2,TYPE_LARGE.toLong() to 1,
   FORMAT_PACKBITS_PALETTE.toLong() to 1,w.toLong() to 2,h.toLong() to 2,chunkStride.toLong() to 2,
   uncompressed.toLong() to 2,payload.size.toLong() to 2,crc.toLong() to 4)
  require(head.size==26){"DEFINE_V2 header must be 26 bytes, was ${head.size}"}
  return head+LargeGuidanceAsset.paletteBytes(palette)}
 /** Probe frames: a real 1x1 asset. v2 commits it (1), a v1 receiver answers 11. */
 fun probeFrames(s:Long,t:Int,id:Int)=listOf(
  defineV2Raw(s,t,id,1,1,PROBE_PAYLOAD.size,1,PROBE_PAYLOAD,crc(PROBE_PAYLOAD),LargeGuidanceAsset.DEFAULT_PALETTE),
  packet(CHUNK,s,t.toLong() to 2,0L to 2,PROBE_PAYLOAD.size.toLong() to 1)+PROBE_PAYLOAD,
  end(s,t,id))
 fun clear(s:Long,id:Int,ordinal:Long)=packet(CLEAR,s,id.toLong() to 2,ordinal to 4)
 fun keep(s:Long,id:Int,ordinal:Long,lease:Int=2000)=packet(KEEP,s,id.toLong() to 2,ordinal to 4,lease.toLong() to 2)
 fun uint(b:ByteArray,p:Int,n:Int):Long{require(p>=0&&n in 1..4&&p+n<=b.size);return (0 until n).fold(0L){v,i->v or ((b[p+i].toLong() and 255) shl (8*i))}}
}
