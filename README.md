# 弯前屏 BendGlance · 摩托导航辅屏

把高德手机版的转向、距离、道路名、红绿灯和车道送到一块 320×170 的摩托导航辅屏。Android Bridge 通过蓝牙连接 LILYGO T-Display-S3（H569），手机负责导航，辅屏显示骑行时需要扫一眼的信息。

<p>
  <img src="artifacts/reference/h569-navigation.png" width="320" alt="H569 导航、推荐车道和红灯倒计时">
  <img src="artifacts/reference/h569-junction-card.png" width="320" alt="实机采集的右转大卡，显示 70 米和锦州大道">
</p>

两张图均由 H569 固件渲染。左图使用示例数据，右图来自 K40 实机导航的右转大卡，保留原画面的 70 米距离。路名已替换为「锦州大道」。

## 首次安装

准备 LILYGO T-Display-S3（H569）、一根 USB 数据线和一部已安装高德地图的 Android 手机。电脑安装 PlatformIO、JDK 17、Android SDK 35 和 Platform-Tools。手机打开 USB 调试，然后在仓库根目录执行。

```sh
pio run -d firmware -e tdisplay-mobile-e1 -t upload
(cd android-bridge && ./gradlew :app:assembleDebug)
adb install android-bridge/app/build/outputs/apk/debug/app-debug.apk
```

打开「摩托导航辅屏」，允许蓝牙连接，再返回高德开始导航。当前手机版入口在 Debug APK，无需填写高德 Key。

## 两种使用方式

| 模式 | 怎么用 | 手机锁屏后 |
|---|---|---|
| **基础导航** | 选择「仅使用基础导航」，允许蓝牙连接，回到高德开始或继续导航。H569 显示转向、距离和道路名，收到有效信息时也显示灯色、倒计时和车道。 | 继续显示基础导航。 |
| **大卡模式** | 选择「开启大卡模式」，完成系统画面共享授权，再点「返回高德导航」。高德出现复杂路口图时，H569 左侧切换为大卡，右侧保留距离、道路和有效的红绿灯信息。 | 结束画面共享，回到基础导航。解锁后可在首页重新开启大卡。 |

<p>
  <img src="artifacts/reference/bridge-basic-ready.png" width="270" alt="基础导航已连接，首页可开启大卡模式或返回高德">
  <img src="artifacts/reference/bridge-card-ready.png" width="270" alt="大卡模式已开启，可返回高德导航或进入低功耗触控锁">
</p>

左图是辅屏连接后的首页，右图是完成画面共享授权后的大卡入口。

首次使用大卡，请在系统辅助功能中开启「高德手机版树探针（Debug）」，供应用识别高德页面和定位路口图。基础导航通过 AIDL 接收，无需开启辅助功能或共享画面。

大卡模式下，可点高德页面右侧的「低功耗」，降低亮度、保持亮屏并防误触。首次使用触控锁时按系统提示允许悬浮窗。长按右下角约 2.5 秒后松手，即可解锁并恢复系统亮度控制。

高德手机版入口目前在 Android **Debug** 变体，已在 K40 和 H569 上验证。大卡需要高德保持亮屏前台，手机画面只短暂出现路口图时，辅屏有可能来不及显示。

## 开发与验证

Android 单测和 H569 主机测试可在不接设备时运行。

```sh
(cd android-bridge && ./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest)
pio pkg install -d firmware -e tdisplay
bash tools/check-core.sh
```

[构建与调试](docs/development/build-and-test.md) · [数据协议](protocol/README.md) · [第三方组件](THIRD_PARTY.md) · [MIT 许可证](LICENSE)

这是独立项目。高德地图需自行安装。
