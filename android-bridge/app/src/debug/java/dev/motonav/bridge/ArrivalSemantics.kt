package dev.motonav.bridge

/**
 * 到达/目的地语义闸门。
 *
 * 只读现有字段 [Navigation.road]：高德把「距终点」文案放在与普通导航完全相同的
 * target 槽位（[AmapMobileAdapter] 的 target 节点）。2026-10-20 12:32:25 起该槽位
 * 的真实取值就是「目的地」，证据见 docs/amap-mobile/wb-ride-02-destination-flag.md。
 *
 * 这里只做全等匹配，不做「附近/终点/旗子」之类的模糊推断：匹配不上就一律按普通
 * 导航处理，普通 maneuver 的严格规则不受影响。
 */
object ArrivalSemantics {
    const val DESTINATION_ROAD = "目的地"
    fun isDestination(road:String?) = road?.trim() == DESTINATION_ROAD
}
