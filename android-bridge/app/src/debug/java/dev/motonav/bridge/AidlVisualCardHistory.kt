package dev.motonav.bridge

/** Do not treat the previous route's still-visible card as a fresh card after a boundary. */
internal class AidlVisualCardHistory {
    private var lastAccepted: ByteArray? = null
    private var awaitingNewRouteCard = false

    fun boundary() {
        awaitingNewRouteCard = lastAccepted != null
    }

    fun allows(signature: ByteArray): Boolean {
        val last = lastAccepted ?: return true
        return !awaitingNewRouteCard || StructureSignature.distance(last, signature) > StructureSignature.CHANGE_DISTANCE
    }

    // Keep route history even when the sender releases its pending or resident card.
    fun acceptedNewCard(signature: ByteArray) {
        lastAccepted = signature.copyOf()
        awaitingNewRouteCard = false
    }
}
