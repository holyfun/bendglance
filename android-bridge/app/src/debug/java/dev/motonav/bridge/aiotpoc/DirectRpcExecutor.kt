package dev.motonav.bridge.aiotpoc

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Same one-worker FIFO, 16 waiting tasks and two-live-executor cap as the frozen probe. */
class DirectRpcExecutor private constructor() : ThreadPoolExecutor(
    1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16),
    { task -> Thread(task, "motonav-direct-aidl").apply { isDaemon = true } }
) {
    private val metricsLock = Any()
    private var accepted = 0L
    private var rejected = 0L
    private var queuePeakObserved = 0
    private var workerState = "NOT_STARTED"
    private var startedNs = 0L
    private var lastWorkMs = 0L
    private var maxWorkMs = 0L
    @Volatile var observer: ((AidlStage) -> Unit)? = null

    override fun execute(command: Runnable) {
        try {
            super.execute(command)
            synchronized(metricsLock) {
                accepted++
                queuePeakObserved = maxOf(queuePeakObserved, queue.size)
            }
        } catch (failure: RejectedExecutionException) {
            synchronized(metricsLock) { rejected++ }
            throw failure
        }
    }

    override fun beforeExecute(thread: Thread, task: Runnable) {
        super.beforeExecute(thread, task)
        synchronized(metricsLock) {
            workerState = "RUNNING"
            startedNs = System.nanoTime()
        }
        observer?.invoke(AidlStage.WORKER_STARTED)
    }

    override fun afterExecute(task: Runnable, failure: Throwable?) {
        synchronized(metricsLock) {
            lastWorkMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            maxWorkMs = maxOf(maxWorkMs, lastWorkMs)
            startedNs = 0L
            workerState = "IDLE"
        }
        observer?.invoke(AidlStage.WORKER_FINISHED)
        super.afterExecute(task, failure)
    }

    fun safeSummary(): String = synchronized(metricsLock) {
        val workMs = if (startedNs == 0L) 0 else TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        "queued=${queue.size} active=${if (workerState == "RUNNING") 1 else 0} accepted=$accepted rejected=$rejected " +
            "queuePeakObserved=$queuePeakObserved worker=$workerState workMs=$workMs " +
            "lastWorkMs=$lastWorkMs maxWorkMs=$maxWorkMs shutdown=$isShutdown liveExecutors=${2 - slots.availablePermits()}"
    }

    override fun terminated() {
        synchronized(metricsLock) { workerState = "TERMINATED" }
        slots.release()
        observer?.invoke(AidlStage.WORKER_TERMINATED)
        super.terminated()
    }

    companion object {
        private val slots = Semaphore(2)
        fun open(): DirectRpcExecutor? = if (slots.tryAcquire()) DirectRpcExecutor() else null
    }
}
