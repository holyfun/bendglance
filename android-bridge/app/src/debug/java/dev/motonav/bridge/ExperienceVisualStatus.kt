package dev.motonav.bridge
/**
 * 产品页箭头提示的纯展示映射：只接收布尔/字符串，不读取传输、单例、时钟或 I/O。
 * 优先级即展示优先级：先说明连接与采集是否成立，再解释具体原因。
 */
object ExperienceVisualStatus {
    fun format(connected:Boolean,captureRunning:Boolean,rawStatus:String):String=when {
        !connected->"等待辅屏连接；请检查 H569 是否已上电，连接会自动重试。"
        !captureRunning->"尚未开启本次手机画面采集；请点击“连接辅屏并开启导航采集”，并在系统弹窗中完成授权。"
        rawStatus.contains("WINDOW_CRITICAL_REGION_OCCLUDED")->"导航区域被遮挡，箭头暂不可用；请移开遮挡后返回高德，等待新画面。"
        rawStatus.contains("NAV_MARKER_NOT_PRESENT")->"等待高德导航画面；请返回高德导航，出现导航画面后自动更新箭头。"
        rawStatus.contains("NO_NEW_FRAME")->"等待新画面；新画面到达前不会沿用旧箭头。"
        rawStatus.contains("FRAME_CLOCK_UNAVAILABLE")->"尚未取得带有效时间的新画面；请等待新画面重新识别。"
        rawStatus.contains("ELIGIBILITY_FAILED")->"当前画面暂不可用；请返回高德前台后重新检查。"
        rawStatus.contains("资产写入失败")||rawStatus.contains("TRANSFER_TIMEOUT")||rawStatus.contains("FINAL_NACK_")->
            "箭头更新失败或尚未完成；请检查连接，详情可在“诊断与记录（可选）”查看。"
        rawStatus.contains("资产已激活")->"辅屏已回传最近一次箭头的激活确认；不代表当前可见箭头仍新鲜、方向准确或已路测验证。"
        rawStatus.startsWith("传输资产")->"正在更新箭头；新画面确认前不会沿用旧方向。"
        rawStatus.contains("CRC提交成功")->"辅屏已确认接收，等待激活确认。"
        else->"当前箭头暂不可用，等待新画面；详细原因可在诊断页查看。"
    }
}
