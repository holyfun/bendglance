package dev.motonav.bridge
/** Main-thread lifecycle guard. */
class RecordingEpoch {
    var current = 0L; private set
    fun next(): Long { current++; return current }
    fun accept(epoch: Long, action: () -> Unit) { if (epoch == current) action() }
}
