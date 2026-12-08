package dev.motonav.bridge

import java.util.Locale

/**
 * Preflight / 链路健康快照：只回答“各环节现在是什么状态、哪一环需要用户操作”。
 *
 * 本文件不引用 Android、不读单例、不发 BLE、不申请授权、不启停采集；所有证据由调用方
 * 通过 [ChainHealthSources] 一次性读入。状态只描述证据能证明到的那一层：
 * BLE 已连接 != 屏正常，协议确认 != LCD 已显示，采集授权 != 当前帧有效。
 */
enum class ChainLevel { READY, DEGRADED, ACTION_REQUIRED, NOT_ACTIVE, UNKNOWN }

enum class ChainId(val label: String) {
    ACCESSIBILITY("辅助功能"),
    NAVIGATION("高德"),
    CAPTURE("手机采集"),
    BLE("蓝牙"),
    DEVICE("辅屏通信"),
    VISUAL("当前画面")
}

/** 一个链环节点的只读快照。[evidence] 说明这个状态到底证明了什么，供 Debug 页与审查使用。 */
data class ChainNode(
    val id: ChainId,
    val level: ChainLevel,
    val value: String,
    val evidence: String,
    val blocksStart: Boolean
)

data class CaptureEvidence(val running: Boolean?,val health:CaptureState?=null,val reason:String?=null)
data class BleEvidence(val connected: Boolean?, val rawStatus: String)
/**
 * 只接受已归属到“当前连接 + 当前视觉会话”的观察值：调用方必须先用
 * `VisualAssetSender.currentAck()` / `currentFailure()` 过滤，旧代次不得传进来。
 */
data class DeviceEvidence(
    /** 当前代次最近一次协议确认的年龄；null 表示本次连接/会话还没有收到回包。 */
    val ackAgeMs: Long?,
    val ackStatus: Int? = null,
    /** 当前代次已知的资产提交失败原因；null 表示没有已知失败。 */
    val failure: String? = null
)
data class NavigationEvidence(
    val context: String?,
    val guidanceObserved: Boolean?,
    val road: String?,
    /** 最近一次发布是否属于当前 owner；false 表示旧数据源/旧实例的记录，不得沿用。 */
    val ownerMatches: Boolean = true
)
/**
 * [frameReady]=null 表示证据不足；false 时 [reason] 说明是哪条既有判定拦下了本帧。
 * [contextEligible] 单独记录“上下文资格”这一层，便于区分“只允许采集”和“实际帧可用”；
 * [frameAgeMs] 是实际帧 producer 年龄，只展示，不参与判定。
 */
data class VisualEvidence(
    val frameReady: Boolean?,
    val reason: String? = null,
    val contextEligible: Boolean? = null,
    val frameAgeMs: Long? = null
)

/**
 * 只读状态来源。方法全部无参、无副作用：实现方只允许读取已有字段，
 * 不得借 Preflight 触发扫描、重连、写特征、授权、启停采集或改动导航状态。
 */
interface ChainHealthSources {
    fun accessibilityReady(): Boolean?
    fun bluetoothAllowed(): Boolean?
    fun sourceSelected(): Boolean?
    fun capture(): CaptureEvidence
    fun ble(): BleEvidence
    fun device(): DeviceEvidence
    fun navigation(): NavigationEvidence
    fun visual(): VisualEvidence
}

/** 本次快照读到的原始证据；用于箭头提示与 Debug 展示，不参与额外推断。 */
data class ChainEvidence(
    val accessibilityReady: Boolean?,
    val bluetoothAllowed: Boolean?,
    val sourceSelected: Boolean?,
    val captureRunning: Boolean?,
    val bleConnected: Boolean?,
    val bleStatus: String,
    val deviceAckAgeMs: Long?,
    val deviceAckStatus: Int?,
    val deviceFailure: String?,
    val navigationContext: String?,
    val guidanceObserved: Boolean?,
    val navigationRoad: String?,
    val visualFrameReady: Boolean?,
    val visualReason: String?,
    val visualContextEligible: Boolean?,
    val visualFrameAgeMs: Long?
)

data class PreflightSnapshot(
    val nodes: List<ChainNode>,
    val overall: ChainLevel,
    val headline: String,
    val detail: String,
    val blocker: ChainId?,
    val evidence: ChainEvidence
) {
    fun node(id: ChainId): ChainNode = nodes.first { it.id == id }
}

object ChainHealth {
    /** 阻断“可以开始导航”的环节顺序；与既有产品提示的先后保持一致。 */
    private val startPriority = listOf(ChainId.ACCESSIBILITY, ChainId.BLE, ChainId.NAVIGATION, ChainId.CAPTURE)

    fun evaluate(sources: ChainHealthSources): PreflightSnapshot {
        val accessibility = sources.accessibilityReady()
        val bluetooth = sources.bluetoothAllowed()
        val selected = sources.sourceSelected()
        val capture = sources.capture()
        val ble = sources.ble()
        val device = sources.device()
        val navigation = sources.navigation()
        val visual = sources.visual()
        val evidence = ChainEvidence(
            accessibilityReady = accessibility,
            bluetoothAllowed = bluetooth,
            sourceSelected = selected,
            captureRunning = capture.running,
            bleConnected = ble.connected,
            bleStatus = ble.rawStatus,
            deviceAckAgeMs = device.ackAgeMs,
            deviceAckStatus = device.ackStatus,
            deviceFailure = device.failure,
            navigationContext = navigation.context,
            guidanceObserved = navigation.guidanceObserved,
            navigationRoad = navigation.road,
            visualFrameReady = visual.frameReady,
            visualReason = visual.reason,
            visualContextEligible = visual.contextEligible,
            visualFrameAgeMs = visual.frameAgeMs
        )

        val accessibilityNode = when (accessibility) {
            null -> node(ChainId.ACCESSIBILITY, ChainLevel.UNKNOWN, "未知", "没有读到辅助功能服务状态。")
            false -> node(ChainId.ACCESSIBILITY, ChainLevel.ACTION_REQUIRED, "需要开启", "未检测到高德树探针服务。")
            true -> node(ChainId.ACCESSIBILITY, ChainLevel.READY, "已开启", "高德树探针服务正在运行。")
        }

        val navigationNode = when {
            selected == false -> node(
                ChainId.NAVIGATION, ChainLevel.ACTION_REQUIRED, "尚未连接",
                "尚未选择高德手机版数据源；连接后才会收到导航观察。"
            )
            !navigation.ownerMatches -> node(
                ChainId.NAVIGATION, ChainLevel.UNKNOWN, "等待观察",
                "最近一次发布不属于当前数据源；不沿用旧导航状态。", false
            )
            navigation.context == null -> node(
                ChainId.NAVIGATION, ChainLevel.UNKNOWN, "等待观察", "还没有收到高德导航发布记录。", false
            )
            navigation.context == "nav" -> node(
                ChainId.NAVIGATION, ChainLevel.READY, "导航中",
                if (navigation.guidanceObserved == true) "最近一次发布 ctx=nav，导航会话活跃。"
                else "最近一次发布 ctx=nav，导航会话活跃；部分引导字段暂不可用，会话本身仍活跃。",
                false
            )
            navigation.context == "idle" -> node(
                ChainId.NAVIGATION, ChainLevel.NOT_ACTIVE, "未开始导航", "最近一次发布 ctx=idle。", false
            )
            else -> node(
                ChainId.NAVIGATION, ChainLevel.UNKNOWN, "无法识别",
                "最近的 ctx 值不在既有取值范围内。", false
            )
        }

        val captureNode = when {
            capture.running==true && capture.health==CaptureState.REAUTH_REQUIRED -> node(
                ChainId.CAPTURE,ChainLevel.ACTION_REQUIRED,"需要重新授权",capture.reason ?: "采集无法恢复；文本导航独立继续。")
            capture.running==true && capture.health==CaptureState.STALLED -> node(
                ChainId.CAPTURE,ChainLevel.ACTION_REQUIRED,"画面已断帧",capture.reason ?: "服务仍在运行，但没有新鲜画面；旧视觉已撤销。")
            capture.running==true && capture.health==CaptureState.RECONFIGURING -> node(
                ChainId.CAPTURE,ChainLevel.DEGRADED,"正在恢复",capture.reason ?: "正在更换采集资源，等待真正的新帧。")
            else -> when (capture.running) {
            null -> node(ChainId.CAPTURE, ChainLevel.UNKNOWN, "未知", "没有读到采集绑定状态。")
            true -> node(
                ChainId.CAPTURE, ChainLevel.READY, "已就绪",
                "采集端 owner/capture 与当前绑定一致，正在运行。"
            )
            false -> node(
                ChainId.CAPTURE, ChainLevel.ACTION_REQUIRED, "需要授权",
                "本次手机画面采集未运行；系统授权只对本次采集有效。"
            )
            }
        }

        val bleNode = when {
            bluetooth == false -> node(
                ChainId.BLE, ChainLevel.ACTION_REQUIRED, "需要蓝牙权限", "系统未授予蓝牙扫描/连接权限。"
            )
            ble.connected == null -> node(ChainId.BLE, ChainLevel.UNKNOWN, "未知", "没有读到辅屏通道状态。")
            ble.connected == false -> node(
                ChainId.BLE, ChainLevel.ACTION_REQUIRED, "未连接",
                "H569 位图通道未就绪；手机会自动重试，不由此页发起连接。"
            )
            writeFailed(ble.rawStatus) -> node(
                ChainId.BLE, ChainLevel.DEGRADED, "已连接（最近写入失败）",
                "通道已就绪，但最近一次资产写入失败；这是通道状态，不是屏幕状态。"
            )
            else -> node(
                ChainId.BLE, ChainLevel.READY, "已连接",
                "H569 位图通道已就绪（服务发现与通知订阅成功）；只证明链路，不证明屏幕显示。"
            )
        }

        val deviceNode = when {
            ble.connected != true -> node(
                ChainId.DEVICE, ChainLevel.UNKNOWN, "无法确认",
                "蓝牙未连接，无法确认设备通信；不把连接状态当作设备健康。", false
            )
            device.failure != null -> node(
                ChainId.DEVICE, ChainLevel.DEGRADED, "资产提交失败",
                "连接仍在，但最近一次箭头资产${failureText(device.failure)}；只说明资产提交结果，不代表 LCD 显示。",
                false
            )
            device.ackAgeMs == null -> node(
                ChainId.DEVICE, ChainLevel.UNKNOWN, "尚未收到协议确认",
                "通道已建立，但本次连接与本次视觉会话还没有收到 H569 的协议确认；连接与确认都不代表 LCD 显示正常。",
                false
            )
            else -> node(
                ChainId.DEVICE, ChainLevel.READY, "最近收到协议确认（${age(device.ackAgeMs)} 前）",
                "最近一次协议确认属于本次连接与本次视觉会话；只证明 H569 回传了确认，不代表 LCD 显示正常。",
                false
            )
        }

        val visualNode = when {
            visual.frameReady == true -> node(
                ChainId.VISUAL, ChainLevel.READY, "本帧可用",
                "实际帧由本次采集产出，晚于最近失效边界，producer 年龄 "
                    + (visual.frameAgeMs?.let { "${it}ms" } ?: "未记录")
                    + "（既有 ${MobileVisualEligibility.FRAME_MAX_AGE_MS}ms 新鲜度）；只代表当前帧，"
                    + "不代表箭头资产已生成、已送达或已显示。",
                false
            )
            visual.reason == VisualFrameReadiness.NO_FRAME_OBSERVED -> node(
                ChainId.VISUAL, ChainLevel.UNKNOWN, "仅上下文允许",
                "上下文资格允许采集，但本次采集还没有产出实际帧；上下文不是帧健康，因此不报就绪。",
                false
            )
            visual.frameReady == null -> node(
                ChainId.VISUAL, ChainLevel.UNKNOWN, "无法确认",
                "没有足够的当前帧证据（${visual.reason ?: "未说明"}）；不沿用旧帧或旧观察行。", false
            )
            capture.running == null -> node(
                ChainId.VISUAL, ChainLevel.UNKNOWN, "无法确认",
                "采集状态未知，无法确认当前画面（${visual.reason ?: "未说明"}）。", false
            )
            capture.running == false -> node(
                ChainId.VISUAL, ChainLevel.NOT_ACTIVE, "未开始",
                "采集未运行，因此没有当前画面。", false
            )
            else -> node(
                ChainId.VISUAL, ChainLevel.UNKNOWN, "等待新画面",
                "采集在运行，但当前帧未通过既有判定（${visual.reason ?: "未说明"}）；不沿用旧帧。",
                false
            )
        }

        val nodes = listOf(
            accessibilityNode, navigationNode, captureNode, bleNode, deviceNode, visualNode
        )
        val blocking = startPriority.map { id -> nodes.first { it.id == id } }
        /** 任何链路的已知失败都降低整体摘要；不因此把连接说成断开，也不影响启动阻断顺序。 */
        val degraded = nodes.firstOrNull { it.level == ChainLevel.DEGRADED }
        val blocker = blocking.firstOrNull { it.blocksStart && it.level == ChainLevel.ACTION_REQUIRED }
            ?: degraded
            ?: blocking.firstOrNull { it.blocksStart && it.level == ChainLevel.UNKNOWN }
        val overall = when {
            blocking.any { it.blocksStart && it.level == ChainLevel.ACTION_REQUIRED } -> ChainLevel.ACTION_REQUIRED
            degraded != null -> ChainLevel.DEGRADED
            blocking.any { it.blocksStart && it.level == ChainLevel.UNKNOWN } -> ChainLevel.UNKNOWN
            else -> ChainLevel.READY
        }

        return PreflightSnapshot(
            nodes, overall, headline(overall, blocker, navigationNode, visualNode, bluetooth),
            detail(overall, blocker, navigationNode, visualNode, bluetooth), blocker?.id, evidence
        )
    }

    private fun node(
        id: ChainId, level: ChainLevel, value: String, evidence: String, blocksStart: Boolean = true
    ) = ChainNode(id, level, value, evidence, blocksStart)

    private fun writeFailed(rawStatus: String) =
        rawStatus.contains("资产写入失败") || rawStatus.contains("ASSET_NOTIFY") || rawStatus.contains("WRITE_FAILED")

    /** 只翻译既有失败代码，不推断原因、不引入阈值。 */
    private fun failureText(raw: String): String = when {
        raw.startsWith("FINAL_NACK_") -> "被辅屏拒绝（status=${raw.removePrefix("FINAL_NACK_")}）"
        raw == "TRANSFER_TIMEOUT" -> "传输超时"
        raw == "WRITE_FAILED" -> "写入失败"
        else -> "未能提交（$raw）"
    }

    private fun headline(
        overall: ChainLevel, blocker: ChainNode?, navigation: ChainNode, visual: ChainNode,
        bluetooth: Boolean?
    ) = when {
        overall == ChainLevel.ACTION_REQUIRED -> when (blocker?.id) {
            ChainId.ACCESSIBILITY -> "需要开启辅助功能"
            ChainId.NAVIGATION -> "尚未连接导航"
            ChainId.BLE -> if (bluetooth == false) "需要蓝牙权限" else "正在连接辅屏"
            ChainId.CAPTURE -> "需要开启手机采集"
            else -> "需要先完成一项设置"
        }
        overall == ChainLevel.DEGRADED -> when (blocker?.id) {
            ChainId.DEVICE -> "链路已连接，但箭头提交未成功"
            else -> "链路已连接，但辅屏通信最近失败"
        }
        overall == ChainLevel.UNKNOWN -> "链路状态未知；请查看诊断页"
        navigation.level == ChainLevel.READY -> "链路已就绪，导航中"
        navigation.level == ChainLevel.NOT_ACTIVE -> "设备链路已就绪，尚未开始导航"
        else -> "设备链路已就绪，等待高德观察"
    }

    private fun detail(
        overall: ChainLevel, blocker: ChainNode?, navigation: ChainNode, visual: ChainNode,
        bluetooth: Boolean?
    ) = when {
        overall == ChainLevel.ACTION_REQUIRED -> when (blocker?.id) {
            ChainId.ACCESSIBILITY -> "开启高德树探针后，距离和道路才能自动更新。"
            ChainId.NAVIGATION -> "点击“连接辅屏并开启导航采集”。"
            ChainId.BLE -> if (bluetooth == false) "允许连接附近设备后再连接辅屏。"
                else "请让 H569 保持上电，手机会自动重试连接。"
            ChainId.CAPTURE -> "文字导航仍可用；箭头需要本次系统画面采集授权。"
            else -> ""
        }
        overall == ChainLevel.DEGRADED -> if (blocker?.id == ChainId.DEVICE)
            "连接仍在，但当前箭头资产未被辅屏接受或传输未完成；可查看诊断页后重试。"
        else "连接仍在，但最近一次箭头写入失败；可检查 H569 与诊断页。"
        overall == ChainLevel.UNKNOWN -> "有环节没有可用证据；本页不猜测状态。"
        navigation.level == ChainLevel.READY && visual.level != ChainLevel.READY -> "导航会话已建立；当前箭头等待新画面。"
        navigation.level == ChainLevel.READY -> "导航文字与当前画面已就绪；保持高德前台。"
        navigation.level == ChainLevel.NOT_ACTIVE -> "开始导航后会自动进入导航页面。"
        else -> "回到高德后会自动观察导航会话。"
    }

    private fun age(ms: Long): String =
        if (ms < 1000) "${ms}ms" else String.format(Locale.US, "%.1fs", ms / 1000.0)
}

/**
 * 传输层只读观察 → 设备证据。调用方只传当前连接/会话的 [DeviceLinkAck]，旧代次必须已过滤；
 * 本函数不做时间推断，年龄为负（时钟回退）时按“没有可信回包”处理。
 */
fun deviceEvidence(ackElapsedMs: Long?, ackStatus: Int?, failure: String?, nowMs: Long): DeviceEvidence =
    DeviceEvidence(
        ackAgeMs = ackElapsedMs?.let { (nowMs - it).takeIf { age -> age >= 0 } },
        ackStatus = ackStatus,
        failure = failure
    )

/** 只做文案与行的选择；不读运行时，不决定状态。 */
object ChainHealthFormatter {
    /** 产品页：固定几行、短句，不出现 owner/capture/CRC 等工程字段。 */
    fun product(snapshot: PreflightSnapshot): String = buildString {
        snapshot.nodes.filter { node ->
            when (node.id) {
                ChainId.ACCESSIBILITY -> node.level != ChainLevel.READY
                ChainId.VISUAL -> snapshot.evidence.captureRunning == true
                else -> true
            }
        }.forEach { appendLine("${it.id.label}：${it.value}") }
        appendLine("当前状态：${snapshot.headline}")
        appendLine("道路／目标：${snapshot.evidence.navigationRoad ?: "等待引导"}")
        append("以上仅表示链路证据；不代表 LCD 显示内容或箭头方向正确。")
    }

    /** 调试页：保留等级、证据与原始状态，便于核对“这个结论从哪来”。 */
    fun debug(snapshot: PreflightSnapshot): String = buildString {
        appendLine("链路快照：${snapshot.overall} · ${snapshot.headline}")
        appendLine("需关注环节：${snapshot.blocker?.label ?: "无"}／说明：${snapshot.detail}")
        snapshot.nodes.forEach { appendLine("${it.id.label}［${it.level}］${it.value} — ${it.evidence}") }
        append("原始证据：BLE=${snapshot.evidence.bleStatus}／ackAgeMs=${snapshot.evidence.deviceAckAgeMs ?: "--"}"
            + "／ackStatus=${snapshot.evidence.deviceAckStatus ?: "--"}／deviceFailure=${snapshot.evidence.deviceFailure ?: "--"}"
            + "／ctx=${snapshot.evidence.navigationContext ?: "--"}／frameReady=${snapshot.evidence.visualFrameReady ?: "--"}"
            + "／frameReason=${snapshot.evidence.visualReason ?: "--"}"
            + "／ctxEligible=${snapshot.evidence.visualContextEligible ?: "--"}"
            + "／frameAgeMs=${snapshot.evidence.visualFrameAgeMs ?: "--"}")
    }

    /** 产品页箭头提示：复用既有 formatter，只用快照里的证据，不再单独读取传输层。 */
    fun arrowHint(snapshot: PreflightSnapshot): String = ExperienceVisualStatus.format(
        snapshot.evidence.bleConnected == true,
        snapshot.evidence.captureRunning == true,
        snapshot.evidence.bleStatus
    )
}
