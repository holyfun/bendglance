package dev.motonav.bridge.aiotpoc

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal interface RouteGeometryTask : Runnable {
    val navigationSession: Long
    val routeRevision: Long
    val roadlinksRevision: Long
    val containsRoute: Boolean
}

/** One serial semantic parser per connection, with two executable slots process-wide. */
internal class RouteGeometryExecutor private constructor() : ThreadPoolExecutor(
    1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(QUEUE_CAPACITY),
    { task -> Thread(task, THREAD_NAME).apply { isDaemon = true } }
) {
    @Volatile var observer: ((AidlStage) -> Unit)? = null

    override fun beforeExecute(thread: Thread, task: Runnable) {
        super.beforeExecute(thread, task)
        observer?.invoke(AidlStage.ROUTE_WORKER_STARTED)
    }

    override fun afterExecute(task: Runnable, failure: Throwable?) {
        observer?.invoke(AidlStage.ROUTE_WORKER_FINISHED)
        super.afterExecute(task, failure)
    }

    override fun terminated() {
        slots.release()
        observer?.invoke(AidlStage.ROUTE_PARSER_CLOSED)
        super.terminated()
    }

    fun submitTask(task: RouteGeometryTask): Boolean = try {
        execute(task)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    fun discardQueuedBefore(session: Long) {
        queue.removeIf { it is RouteGeometryTask && it.navigationSession < session }
    }

    fun discardQueuedBeforeRevision(revision: Long) {
        queue.removeIf { it is RouteGeometryTask && it.routeRevision < revision }
    }

    fun discardQueuedRoadlinksBefore(revision: Long) {
        queue.removeIf { it is RouteGeometryTask && !it.containsRoute && it.roadlinksRevision < revision }
    }

    companion object {
        const val QUEUE_CAPACITY = 2
        const val THREAD_NAME = "motonav-route-geometry"
        private val slots = Semaphore(2)
        fun open(): RouteGeometryExecutor? = if (slots.tryAcquire()) RouteGeometryExecutor() else null
    }
}
