package dev.motonav.bridge
import java.util.UUID

data class SourceToken(val instanceId: String, val source: String, val generation: Long)

/** All operations belong to the publisher's serialized/main thread. */
class SourceFence(private val instanceId: String = UUID.randomUUID().toString()) {
    private var generation = 0L
    var owner: SourceToken? = null; private set
    fun select(source: String): SourceToken {
        invalidate()
        return SourceToken(instanceId, source, generation).also { owner = it }
    }
    fun invalidate() { generation++; owner = null }
    fun submit(token: SourceToken, commit: () -> Unit): Boolean {
        if (owner != token) return false
        commit(); return true
    }
}
