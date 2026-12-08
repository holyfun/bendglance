package dev.motonav.bridge

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A session owns its counters, so late completion from an older session cannot contaminate it. */
class WriteHealth {
    private val lost = AtomicLong(); private val errors = AtomicLong()
    val dropped: Long get() = lost.get()
    val failures: Long get() = errors.get()
    @Volatile var lastError: String? = null; private set
    internal fun drop() { lost.incrementAndGet() }
    internal fun fail(e: Exception) { errors.incrementAndGet(); lastError = "${e.javaClass.simpleName}: ${e.message}".take(1000) }
}
/** One disk thread. Bounded data admission includes in-flight work; lifecycle barriers always fit. */
class BackgroundWriter(private val capacity: Int = 2048, name: String = "moto-blackbox",
                       private val onError: (Exception) -> Unit = {}) {
    private data class Work(val data: Boolean, val health: WriteHealth, val write: (() -> Unit)?)
    private val queue = LinkedBlockingQueue<Work>()
    private val pending = AtomicInteger()
    private val admission = Any()
    private var closed = false
    private val defaultHealth = WriteHealth()
    val dropped: Long get() = defaultHealth.dropped
    val failures: Long get() = defaultHealth.failures
    val lastError: String? get() = defaultHealth.lastError
    init {
        require(capacity > 0)
        Thread({
            while (true) {
                val work = queue.take(); val write = work.write ?: break
                try { write() }
                catch (e: Exception) { work.health.fail(e); onError(e) }
                finally { if (work.data) pending.decrementAndGet() }
            }
        }, name).apply { isDaemon = true; start() }
    }
    fun submit(health: WriteHealth = defaultHealth, write: () -> Unit): Boolean = synchronized(admission) {
        if (closed || pending.get() >= capacity) { health.drop(); false }
        else { pending.incrementAndGet(); queue.add(Work(true, health, write)); true }
    }
    /** For start/stop/export barriers only, never high-rate sample input. */
    fun control(health: WriteHealth = defaultHealth, write: () -> Unit) = synchronized(admission) {
        check(!closed) { "Writer is closed" }; queue.add(Work(false, health, write)); Unit
    }
    fun close() = synchronized(admission) {
        if (!closed) { closed = true; queue.add(Work(false, defaultHealth, null)) }; Unit
    }
}
