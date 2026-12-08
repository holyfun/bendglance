package dev.motonav.bridge

/** Stops only the endpoint owned by this source and detaches that exact endpoint later. */
object AidlVisualCaptureTeardown {
    fun stop(evidence: MobileEv1Evidence, owner: SourceToken) {
        val endpoint = evidence.m2b?.takeIf { it.owner == owner } ?: return
        endpoint.stop { evidence.detachM2b(endpoint) }
    }
}
