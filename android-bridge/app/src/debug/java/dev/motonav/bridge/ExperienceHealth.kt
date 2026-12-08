package dev.motonav.bridge
/** 只读用户级健康摘要；不启动导航，不修改权限/系统设置，也不改变publisher。 */
data class ExperienceHealthInput(val accessibilityReady:Boolean,val mobileSelected:Boolean,val bluetoothAllowed:Boolean,
    val bleReady:Boolean,val captureRunning:Boolean,val amapForeground:Boolean,val navigationActive:Boolean,val visualAvailable:Boolean)
data class ExperienceHealthStatus(val ready:Boolean,val title:String,val detail:String)
object ExperienceHealth {
    fun evaluate(input:ExperienceHealthInput):ExperienceHealthStatus {
        fun wait(title:String,detail:String)=ExperienceHealthStatus(false,title,detail)
        if(!input.accessibilityReady)return wait("需要开启辅助功能","开启高德树探针后，距离和道路才能自动更新。")
        if(!input.bluetoothAllowed)return wait("需要蓝牙权限","允许连接附近设备后再连接辅屏。")
        if(!input.mobileSelected)return wait("尚未连接导航","点击连接辅屏并开启导航采集。")
        if(!input.bleReady)return wait("正在连接辅屏","请让H569保持上电，手机会自动重试连接。")
        if(!input.captureRunning)return wait("需要开启手机采集","文字导航仍可用；箭头需要本次系统画面采集授权。")
        val detail=when {
            !input.amapForeground->"采集链路准备就绪；请返回高德前台。高德未开始导航时显示待机。"
            !input.navigationActive->"高德未开始导航；开始后自动进入导航页面。"
            !input.visualAvailable->"导航文字运行中；等待当前可用箭头，不沿用旧图像。"
            else->"导航文字和当前箭头已就绪；保持高德前台。"
        }
        return ExperienceHealthStatus(true,"准备就绪",detail)
    }
}
