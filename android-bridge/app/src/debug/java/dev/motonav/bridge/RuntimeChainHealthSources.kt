package dev.motonav.bridge

import android.os.SystemClock

/**
 * 只读适配器：把既有单例/字段翻译成 [ChainHealthSources]。
 *
 * 只读约束：不调用 start/stop/enable/disable/requestSnapshot/connect/authorize，
 * 不写日志、不改 MTU、不延长任何 TTL，也不修改导航状态。这里读到的每个值在
 * Preflight 出现之前就已经存在。
 */
class RuntimeChainHealthSources(
    private val bluetoothAllowed: Boolean?,
    private val now: () -> Long = { SystemClock.elapsedRealtime() }
) : ChainHealthSources {
    private val evidence get() = MobileEv1Evidence.shared
    private val transport get() = MobileBitmapRuntime.transport

    override fun accessibilityReady(): Boolean? = AmapAccessibilityProbeService.active != null

    override fun bluetoothAllowed(): Boolean? = bluetoothAllowed

    override fun sourceSelected(): Boolean? = evidence.owner()?.let { it.source == "mobile" }

    override fun capture(): CaptureEvidence {
        val endpoint = evidence.m2b
        val inputs = MobileVisualRuntime.inputs.snapshot()
        val owner = evidence.owner()
        val capture = MobileVisualRuntime.fence.current
        // 与产品页同一组绑定校验；这里不要求 productMode，因为预检描述的是“采集是否在跑”。
        val bound = ExperienceCaptureBinding.bound(
            owner, capture, inputs, endpoint?.owner, endpoint?.token,
            endpoint?.running?.invoke() == true
        )
        val h=MobileVisualRuntime.captureHealth?.takeIf {it.captureGeneration==capture?.generation}
        return CaptureEvidence(bound,h?.state,h?.lastCaptureFailureReason)
    }

    override fun ble(): BleEvidence = BleEvidence(transport.connected, transport.status)

    override fun device(): DeviceEvidence {
        // 只接受归属到当前连接与当前视觉会话的回包；断连重连或新绑定后，旧 ACK 不再代表现在。
        val ack = transport.currentAck()
        return deviceEvidence(ack?.elapsedMs, ack?.status, transport.currentFailure()?.reason, now())
    }

    override fun navigation(): NavigationEvidence {
        val owner = evidence.owner() ?: return NavigationEvidence(null, null, null, false)
        val published = evidence.lastPublication ?: return NavigationEvidence(null, null, null)
        if (visualOwner(published.optJSONObject("owner")) != owner)
            return NavigationEvidence(null, null, null, false)
        val row = published.optJSONObject("normalized") ?: return NavigationEvidence(null, null, null, false)
        val nav = row.optJSONObject("nav")
        val guidance = nav != null && listOf("next", "road", "remain", "time").any { !nav.isNull(it) }
        val road = nav?.optString("road")?.takeUnless { it.isEmpty() || it == "null" }
        return NavigationEvidence(row.optString("ctx").takeUnless { it.isEmpty() }, guidance, road)
    }

    override fun visual(): VisualEvidence {
        val inputs = MobileVisualRuntime.inputs.snapshot()
        val capture = MobileVisualRuntime.fence.current
        // 实际帧证据：分类器路径看 inputs.sample，位图路径看位图管线最后的实际帧。
        // 只接受本次 capture 的证据；没有就交给判定输出 NO_FRAME_OBSERVED。
        val sample = inputs.sample?.takeIf { it.capture == capture }?.asFrameEvidence()
        val frame = sample ?: MobileBitmapRuntime.frameObservation?.takeIf { it.capture == capture }
        return VisualFrameReadiness.evaluate(inputs, evidence.owner(), capture, frame, now())
    }
}
