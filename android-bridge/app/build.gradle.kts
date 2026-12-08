plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
// The device is shared, and every debug build shares one applicationId. The harness compares
// this id against the one stamped on each log row before it trusts a capture.
val debugBuildId = providers.environmentVariable("MOTO_NAV_DEBUG_BUILD_ID").orElse("UNSTAMPED").get()
require(debugBuildId.matches(Regex("[A-Za-z0-9_.+-]{1,100}"))) { "Invalid Debug build id" }
android {
    namespace = "dev.motonav.bridge"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.motonav.bridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.1.4.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    buildFeatures { buildConfig = true; aidl = true }
    buildTypes { getByName("debug") {
        versionNameSuffix = "-mobile-m1-m2a-ev1-m2c-bitmap"
        buildConfigField("String","EV1_BUILD_ID","\"$debugBuildId\"")
    } }
}
// Leave the id next to the APK, so a tool does not have to unpack dex to learn what it just built.
tasks.matching { it.name == "assembleDebug" }.configureEach { doLast {
    val stamp = layout.buildDirectory.file("outputs/apk/debug/build-id.txt").get().asFile
    stamp.parentFile.mkdirs()
    stamp.writeText(debugBuildId)
} }
dependencies {
    add("debugImplementation", "com.github.luben:zstd-jni:1.5.7-3@aar")
    add("testDebugImplementation", "com.github.luben:zstd-jni:1.5.7-3")
    add("testDebugImplementation", "org.robolectric:robolectric:4.14.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
