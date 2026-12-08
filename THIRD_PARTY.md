# 第三方组件

Android 构建使用 Gradle Wrapper、Android Gradle Plugin、Kotlin 和 [zstd-jni](https://github.com/luben/zstd-jni)。依赖版本由 Gradle 文件固定。Wrapper 自带的声明保留。

固件由 PlatformIO 获取 ESP32 Arduino 框架及 [ArduinoJson](https://github.com/bblanchon/ArduinoJson)、[NimBLE-Arduino](https://github.com/h2zero/NimBLE-Arduino)、[TFT_eSPI](https://github.com/Bodmer/TFT_eSPI)、[U8g2_for_TFT_eSPI](https://github.com/Bodmer/U8g2_for_TFT_eSPI)。具体版本见 [platformio.ini](firmware/platformio.ini)。各依赖和字体使用各自的上游条款。

高德地图由使用者单独安装。源代码中的 AIDL 文件是用于兼容的接口声明。README 的右转大卡来自 K40 上的高德实机导航，路名已替换。图中的第三方画面保留原权利归属。

[MIT 许可证](LICENSE)适用于 BendGlance 自有代码和文档。第三方组件及随其提供的素材沿用各自的许可。
