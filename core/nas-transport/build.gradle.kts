import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val nativeRoot = rootProject.file(".nas-native")
val watchRoot = rootProject.file(".nas-watch-native")
val watchLib = watchRoot.resolve("jniLibs/arm64-v8a/libeasytier_android_jni.so")
val nativeLib = nativeRoot.resolve("jniLibs/arm64-v8a/libeasytier_android_jni.so")
val licenseFile = nativeRoot.resolve("assets/EasyTier-LGPL.txt")
val gplFile = nativeRoot.resolve("assets/EasyTier-GPL.txt")
val hasNative = providers.gradleProperty("nasNative").orNull?.toBooleanStrict() ?: true
if (!hasNative) {
    check(providers.gradleProperty("nasProbe").orNull != "true") {
        "组网验证包需要 EasyTier 原生库，请移除 -PnasNative=false"
    }
    logger.warn("【家庭 NAS】nasNative=false，仅启用局域网，外网组网不可用。")
}

android {
    namespace = "com.blitz.core.nas"
    compileSdk = 36
    defaultConfig {
        minSdk = 24
        buildConfigField("boolean", "EASYTIER_PACKAGED", hasNative.toString())
        buildConfigField("boolean", "AUTO_LOOPBACK", "false")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        create("watch") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            buildConfigField("boolean", "AUTO_LOOPBACK", "true")
        }
    }
    if (providers.gradleProperty("nasWatchTest").orNull == "true") testBuildType = "watch"
    // 每个变体只提供一份同名 JNI 库，不依赖打包时的覆盖顺序。
    for (type in listOf("debug", "release")) sourceSets.getByName(type) {
        if (hasNative) jniLibs.srcDir(nativeRoot.resolve("jniLibs"))
    }
    if (hasNative) {
        sourceSets.getByName("main").assets.srcDir(nativeRoot.resolve("assets"))
        sourceSets.getByName("watch").jniLibs.srcDir(watchRoot.resolve("jniLibs"))
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
}

if (hasNative) {
    val verifyEasyTier by tasks.registering {
        val binaries = fileTree(nativeRoot)
        inputs.files(binaries)
        doLast {
            check(binaries.files == setOf(nativeLib, licenseFile, gplFile)) {
                "请核对 Git 检出的 .nas-native 目录，原生库或许可缺失，或存在额外文件。仅局域网构建可用 -PnasNative=false"
            }
            fun File.sha256() = MessageDigest.getInstance("SHA-256").digest(readBytes())
                .joinToString("") { "%02x".format(it) }
            check(nativeLib.sha256() == "850f7f41659da635851935497c0f848475cd1682451c9940dde9833cddfb7dbe" &&
                licenseFile.sha256() == "e3a994d82e644b03a792a930f574002658412f62407f5fee083f2555c5f23118" &&
                gplFile.sha256() == "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986") {
                "EasyTier 2.7.2 原生库或 LGPL 许可摘要不符，需复核原生构建。"
            }
        }
    }
    tasks.named("preBuild").configure { dependsOn(verifyEasyTier) }
    val verifyWatchEasyTier by tasks.registering {
        val binaries = fileTree(watchRoot)
        inputs.files(binaries)
        doLast {
            check(binaries.files == setOf(watchLib)) { "请检查 .nas-watch-native 中的东看看通用原生库" }
            val digest = MessageDigest.getInstance("SHA-256").digest(watchLib.readBytes())
                .joinToString("") { "%02x".format(it) }
            check(digest == "7554cf71ce5fc3c0f35fee603bd880f7bd5e9c049977ade279c0ce3b739ba895") {
                "EasyTier 东看看通用版原生库摘要不符"
            }
        }
    }
    tasks.matching { it.name == "preWatchBuild" }.configureEach { dependsOn(verifyWatchEasyTier) }
}

dependencies {
    implementation(project(":core:designsystem"))
    api(libs.okhttp)
    api(libs.coroutines.android)
    implementation(libs.gson)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.okhttp.tls)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
