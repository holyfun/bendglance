package dev.motonav.bridge

/** One owned image while context is being read. No timestamps are changed. */
class PendingVisualFrame<T>:AutoCloseable {
    data class Entry<T>(val value:T,val lease:VisualImageLease)
    private var pending:Entry<T>?=null
    private var closed=false
    private var accepting=true
    @Synchronized fun begin(value:T,lease:VisualImageLease) {
        if(closed) {lease.close();return}
        accepting=true;offer(value,lease)
    }
    @Synchronized fun offer(value:T,lease:VisualImageLease) {
        if(closed || !accepting) {lease.close();return}
        pending?.lease?.close()
        pending=Entry(value,lease)
    }
    @Synchronized fun take():Entry<T>? = pending.also {pending=null;accepting=false}
    @Synchronized fun discard() {accepting=false;pending?.lease?.close();pending=null}
    @Synchronized override fun close() {closed=true;discard()}
}
