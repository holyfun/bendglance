package dev.motonav.bridge

/** Caller-thread owned, one running read + one newest pending read. No provider work on caller. */
class LatestEvidenceReadQueue(private val worker:((()->Unit)->Unit),private val caller:((()->Unit)->Unit)) {
 private data class Job(val launch:()->Unit,val drop:()->Unit,val priority:Boolean)
 private var busy=false;private var closed=false;private var pending:Job?=null
 private var sequence=0L
 private val outstanding=mutableSetOf<Long>()
 private data class Barrier(val ids:Set<Long>,val done:()->Unit)
 private val barriers=mutableListOf<Barrier>()
 /** Wait for prior reads to deliver or be explicitly dropped; future reads cannot delay sealing. */
 fun checkpoint(done:()->Unit){
  if(outstanding.isEmpty())done() else barriers.add(Barrier(outstanding.toSet(),done))
 }
 private fun complete(id:Long){
  outstanding.remove(id)
  val ready=barriers.filter {b->b.ids.none {it in outstanding}}
  barriers.removeAll(ready.toSet())
  ready.forEach {it.done()}
 }
 fun <T> submit(read:()->T,deliver:(Result<T>)->Unit,dropped:()->Unit,priority:Boolean=false) {
  if(closed){dropped();return}
  val id=++sequence;outstanding.add(id)
  val drop={try {dropped()} finally {complete(id)}}
  val job=Job({worker {
   val result=runCatching(read)
   caller {
    try {if(!closed)deliver(result) else dropped()}
    finally {complete(id);busy=false;val next=pending;pending=null;if(!closed&&next!=null)start(next)}
   }
  }},drop,priority)
  if(busy){if(pending?.priority==true && !priority){drop();return};pending?.drop?.invoke();pending=job}else start(job)
 }
 private fun start(job:Job){busy=true;job.launch()}
 fun close(){closed=true;pending?.drop?.invoke();pending=null}
}

/** Captured time is never refreshed by reading the cache. Structural events fence immediately. */
data class VisualEvidenceStamp(val owner:SourceToken?,val windowRevision:Long,val startedMs:Long,val finishedMs:Long) {
 fun rejectReason(currentOwner:SourceToken?,revision:Long,captureStartedMs:Long,nowMs:Long):String? = when {
  owner==null || owner!=currentOwner -> "CONTEXT_OWNER_CHANGED"
  windowRevision!=revision -> "CONTEXT_WINDOW_CHANGED"
  startedMs<captureStartedMs -> "CONTEXT_CAPTURE_CHANGED"
  finishedMs<startedMs || nowMs<finishedMs -> "CONTEXT_CLOCK_INVALID"
  nowMs-startedMs>=750 -> "CONTEXT_REFRESH_PENDING"
  else -> null
 }
 fun usable(currentOwner:SourceToken?,revision:Long,captureStartedMs:Long,nowMs:Long):Boolean =
  rejectReason(currentOwner,revision,captureStartedMs,nowMs)==null
}
data class CapturedAmapTree(val stamp:VisualEvidenceStamp,val json:String,val amapFocused:Boolean=false)
