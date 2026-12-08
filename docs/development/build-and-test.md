# 构建与调试

Android 使用 JDK 17、Android SDK 35 和仓库内的 Gradle Wrapper。Android Studio 可生成本地的 `android-bridge/local.properties`，命令行环境也可以设置 `ANDROID_HOME`。

```sh
cd android-bridge
./gradlew :app:assembleDebug :app:assembleRelease
./gradlew :app:testDebugUnitTest :app:testReleaseUnitTest
```

手机版基础导航、大卡和触控锁在 Debug 变体中。Debug APK 使用本机调试签名。首次安装可按 [README](../../README.md) 完成 USB 调试、刷写和授权。

固件环境为 `tdisplay-mobile-e1`，对应标准 LILYGO T-Display-S3（H569）。主机测试用到 C++17 编译器和 PlatformIO 安装的固定依赖。

```sh
pio run -d firmware -e tdisplay-mobile-e1
pio pkg install -d firmware -e tdisplay
bash tools/check-core.sh
```

公开测试使用合成输入。实机采集、历史回放和早期视觉箭头分类实验的模板留在开发存档中。大卡入口使用位图链路，无需这些模板。
