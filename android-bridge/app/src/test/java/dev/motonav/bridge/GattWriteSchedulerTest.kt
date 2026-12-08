package dev.motonav.bridge
import org.junit.Assert.*
import org.junit.Test
class GattWriteSchedulerTest {
 @Test fun oneCardWriteGetsThroughContinuousNavWithoutSplittingANavFrame(){
  val q=GattWriteScheduler()
  val chunks=ArrayDeque(listOf(byteArrayOf(91),byteArrayOf(92)))
  val active=("a".repeat(35)+"\n").toByteArray()
  val idle="idle\n".toByteArray()
  var nav=active
  fun select()=q.next(23,{nav},{urgent->if(urgent)null else chunks.removeFirstOrNull()},
   yieldNavToAuxiliary={it.contentEquals(active)})!!
  fun complete(packet:GattWrite,isNav:Boolean){assertEquals(isNav,packet.nav);q.complete(true)}
  q.requestNav()
  complete(select(),true)
  q.requestNav()
  complete(select(),true)
  complete(select(),false)
  complete(select(),true)
  q.requestNav()
  complete(select(),true)
  nav=idle
  val boundary=select()
  complete(boundary,true)
  assertArrayEquals(idle,boundary.bytes)
  assertEquals(1,chunks.size)
 }
 @Test fun exitArrivingDuringTheCardWriteReplacesDeferredNav(){
  val q=GattWriteScheduler()
  q.requestNav()
  val active="active\n".toByteArray()
  val idle="idle\n".toByteArray()
  var nav=active
  fun select()=q.next(247,{nav},{urgent->if(urgent)null else byteArrayOf(1)},
   yieldNavToAuxiliary={it.contentEquals(active)})!!
  assertTrue(select().nav)
  q.complete(true)
  q.requestNav()
  assertFalse(select().nav)
  nav=idle
  q.requestNav()
  q.complete(true)
  assertArrayEquals(idle,select().bytes)
 }
 @Test fun oneInflightWriteAndNavCanPreemptAtEveryAssetChunkBoundary(){
  val q=GattWriteScheduler();val a=ArrayDeque<ByteArray>();repeat(100){a.add(byteArrayOf(it.toByte()))}
  fun aux(urgent:Boolean)=if(urgent)null else a.removeFirstOrNull()
  val first=q.next(23,{"nav1\n".toByteArray()},::aux)!!;assertFalse(first.nav)
  q.requestNav();assertNull(q.next(23,{"nav1\n".toByteArray()},::aux))
  q.complete(true);val n=q.next(23,{"nav1\n".toByteArray()},::aux)!!;assertTrue(n.nav);assertArrayEquals("nav1\n".toByteArray(),n.bytes)
  q.complete(true);assertFalse(q.next(23,{"nav2\n".toByteArray()},::aux)!!.nav)
 }
 @Test fun clearCanInterruptNavButNoAuxMeansIdenticalNavFragmentation(){
  val q=GattWriteScheduler();val source="x".repeat(35)+"\n";q.requestNav()
  val first=q.next(23,{source.toByteArray()},{null})!!;assertEquals(20,first.bytes.size);q.complete(true)
  val clear=q.next(23,{error("must not regenerate queued nav")},{urgent->if(urgent)byteArrayOf(99) else null})!!;assertFalse(clear.nav);q.complete(true)
  val last=q.next(23,{error("must not regenerate queued nav")},{null})!!;assertTrue(last.nav)
  assertArrayEquals(source.toByteArray(),first.bytes+last.bytes)
 }
 @Test fun sourceIsGeneratedAtTransmissionAndResetDropsOldInflight(){
  val q=GattWriteScheduler();var seq=0;q.requestNav();q.requestNav()
  assertEquals("1\n",q.next(23,{"${++seq}\n".toByteArray()},{null})!!.bytes.toString(Charsets.UTF_8))
  q.reset();q.requestNav();assertEquals("2\n",q.next(23,{"${++seq}\n".toByteArray()},{null})!!.bytes.toString(Charsets.UTF_8))
 }
 @Test fun duplicateNavCanLeaveBandwidthButChangedNavStillPreempts(){
  val q=GattWriteScheduler();q.requestNav()
  val asset=q.next(23,{"same\n".toByteArray()},{urgent->if(urgent)null else byteArrayOf(1)},{false})!!
  assertFalse(asset.nav);q.complete(true);q.requestNav()
  val changed=q.next(23,{"changed\n".toByteArray()},{urgent->if(urgent)null else byteArrayOf(2)},{true})!!
  assertTrue(changed.nav);assertArrayEquals("changed\n".toByteArray(),changed.bytes)
 }
}
