package dev.motonav.bridge
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
class VisualImagePool(private val failed:(Exception)->Unit={}) {
    private val leases=ConcurrentHashMap.newKeySet<VisualImageLease>()
    val activeCount get()=leases.size
    fun lease(release:()->Unit):VisualImageLease {
        lateinit var lease:VisualImageLease
        lease=VisualImageLease {
            try {release()}catch(e:Exception) {failed(e)}finally {leases.remove(lease)}
        }
        leases.add(lease);return lease
    }
    fun closeAll() {leases.toList().forEach {it.close()}}
}
class VisualImageLease(private val release:()->Unit):AutoCloseable {
    private val state=AtomicBoolean()
    val closed get()=state.get()
    override fun close() {if(state.compareAndSet(false,true))release()}
}
class VisualResourceLease(private val token:VisualCaptureToken,private val fence:VisualEpochFence,
    private val releases:List<()->Unit>,private val failed:(Exception)->Unit={}):AutoCloseable {
    private val closed=AtomicBoolean()
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        fence.stop(token)
        for(release in releases)try {release()} catch(e:Exception) {failed(e)}
    }
}
