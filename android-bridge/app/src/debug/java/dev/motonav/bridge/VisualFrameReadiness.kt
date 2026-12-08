package dev.motonav.bridge

/**
 * 实际帧证据：最近一次到达帧管线的帧，以及既有判定是否接受了它。
 *
 * [producerElapsedMs] 是帧的生产时刻（elapsedRealtime 域，由既有帧时钟换算）；`null` 表示
 * 该帧没有可信时钟。[usable]=false 时 [reason] 是既有管线给出的拒绝原因（如 `NO_NEW_FRAME`、
 * `FRAME_STALE`）。本类型只描述已经发生的事实，不参与任何发送或采集决策。
 */
data class FrameEvidence(
    val capture: VisualCaptureToken?,
    val owner: SourceToken?,
    val producerElapsedMs: Long?,
    val usable: Boolean,
    val reason: String?
)

/** 分类器路径（`inputs.sample`）的真实帧证据；`turn=UNAVAILABLE` 即该帧未被接受。 */
fun VisualTurnSample.asFrameEvidence() = FrameEvidence(
    capture, owner, producerElapsedMs, turn != VisualTurn.UNAVAILABLE, reason
)

/**
 * 只读“当前帧是否可用”判定。分两层，缺一不可：
 *
 * 1. **上下文资格**：读 [MobileVisualRuntime.inputs] 的不可变资格缓存，复核 owner/capture、
 *    资格缓存、既有 750ms 读窗口与 1500ms M1 窗口。这一层每 500ms 可以由心跳独立刷新，
 *    **允许采集 != 有可用帧**。
 * 2. **实际帧**：必须存在本次 capture/owner 的真实帧证据，且 producer 时间不早于最近失效
 *    边界、年龄不超过既有 `MobileVisualEligibility.FRAME_MAX_AGE_MS`（500ms）。
 *
 * 只有两层都通过才返回 `frameReady=true`。只有上下文、没有实际帧时输出
 * [NO_FRAME_OBSERVED]，由展示层命名为“仅上下文允许”，不得当作帧健康。
 *
 * 本对象不读诊断行、不读写传输、不触发采集、不改变 eligibility；阈值全部来自既有判定。
 */
object VisualFrameReadiness {
    /** 与既有产品判定一致，不新增阈值。 */
    const val ELIGIBILITY_MAX_AGE_MS = 750L

    /** 上下文允许、但本次采集还没有产出任何实际帧。 */
    const val NO_FRAME_OBSERVED = "NO_FRAME_OBSERVED"

    fun evaluate(
        inputs: VisualTurnInputs,
        owner: SourceToken?,
        capture: VisualCaptureToken?,
        frame: FrameEvidence?,
        nowMs: Long
    ): VisualEvidence {
        val current = inputs.currentCapture ?: return VisualEvidence(false, "CAPTURE_NOT_RUNNING")
        if (owner == null || inputs.captureOwner != owner) return VisualEvidence(null, "CAPTURE_OWNER_UNVERIFIED")
        if (capture == null || capture != current) return VisualEvidence(null, "CAPTURE_EPOCH_CHANGED")
        val e = inputs.eligibility ?: return VisualEvidence(null, "ELIGIBILITY_NOT_EVALUATED")
        if (e.capture != current) return VisualEvidence(null, "ELIGIBILITY_CAPTURE_CHANGED")
        if (e.owner != owner || e.m1Owner != owner) return VisualEvidence(null, "ELIGIBILITY_OWNER_CHANGED")
        if (nowMs < e.readElapsedMs) return VisualEvidence(null, "CLOCK_REVERSED")
        if (nowMs - e.readElapsedMs >= ELIGIBILITY_MAX_AGE_MS) return VisualEvidence(null, "ELIGIBILITY_STALE")
        val m1 = e.m1ObservedAtMs ?: return VisualEvidence(null, "M1_OBSERVATION_MISSING")
        if (nowMs < m1 || nowMs - m1 >= MobileVisualEligibility.CONTEXT_MAX_AGE_MS)
            return VisualEvidence(null, "M1_OBSERVATION_STALE")
        // 上下文明确不允许：不需要再看帧，也不能拿旧帧兜底。
        if (!e.eligible) return VisualEvidence(false, e.reason, contextEligible = false)

        // 以下只认实际帧；上下文允许本身不构成“本帧可用”。
        val f = frame ?: return VisualEvidence(null, NO_FRAME_OBSERVED, contextEligible = true)
        if (f.capture != current) return VisualEvidence(null, "FRAME_CAPTURE_CHANGED", contextEligible = true)
        if (f.owner != owner) return VisualEvidence(null, "FRAME_OWNER_CHANGED", contextEligible = true)
        if (!f.usable) return VisualEvidence(false, f.reason ?: "FRAME_NOT_USABLE", contextEligible = true)
        val at = f.producerElapsedMs
            ?: return VisualEvidence(null, "FRAME_CLOCK_UNVERIFIED", contextEligible = true)
        if (at < e.minFrameElapsedMs)
            return VisualEvidence(null, "FRAME_BEFORE_RECOVERY_BOUNDARY", contextEligible = true)
        if (nowMs < at) return VisualEvidence(null, "CLOCK_REVERSED", contextEligible = true)
        val age = nowMs - at
        if (age >= MobileVisualEligibility.FRAME_MAX_AGE_MS)
            return VisualEvidence(false, "FRAME_STALE", contextEligible = true, frameAgeMs = age)
        return VisualEvidence(true, "ELIGIBLE", contextEligible = true, frameAgeMs = age)
    }
}
