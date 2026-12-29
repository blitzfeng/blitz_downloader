import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val nativeRoot = rootProject.file(".nas-native")
val nativeLib = nativeRoot.resolve("jniLibs/arm64-v8a/libeasytier_android_jni.so")
val licenseFile = nativeRoot.resolve("assets/EasyTier-LGPL.txt")
val hasNative = providers.gradleProperty("nasNative").orNull?.toBooleanStrict() ?: nativeLib.isFile
if (!hasNative) {
    check(providers.gradleProperty("nasProbe").orNull != "true") {
        "组网验证包需要 EasyTier 原生库。请先执行 tools/nas-probe/native.sh"
    }
    logger.warn("【家庭 NAS】仅启用局域网，外网组网不可用。请执行 tools/nas-probe/native.sh 后重新构建。")
}

android {
    namespace = "com.blitz.core.nas"
    compileSdk = 36
    defaultConfig {
        minSdk = 24
        buildConfigField("boolean", "EASYTIER_PACKAGED", hasNative.toString())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    if (hasNative) sourceSets.getByName("main") {
        jniLibs.srcDir(nativeRoot.resolve("jniLibs"))
        assets.srcDir(nativeRoot.resolve("assets"))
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
            check(binaries.files == setOf(nativeLib, licenseFile)) {
                "原生库或许可缺失，或存在额外文件。请检查 .nas-native 并重新执行 tools/nas-probe/native.sh"
            }
            fun File.sha256() = MessageDigest.getInstance("SHA-256").digest(readBytes())
                .joinToString("") { "%02x".format(it) }
            check(nativeLib.sha256() == "1e44ad4d53c5f14c185d18be2bfb151ce057064556ff5c17e5126339c1575f47" &&
                licenseFile.sha256() == "e3a994d82e644b03a792a930f574002658412f62407f5fee083f2555c5f23118") {
                "EasyTier 2.7.2 原生库或 LGPL 许可摘要不符，需复核原生构建。"
            }
        }
    }
    tasks.named("preBuild").configure { dependsOn(verifyEasyTier) }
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
