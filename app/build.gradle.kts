plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.google.devtools.ksp)
}

// Android 本地集成测试单独启用，常规编译和 JVM 测试无需 Android 模拟运行库。
val diagnosticValidation = providers.gradleProperty("diagnosticValidation").orNull == "true"

// 独立验证包只在显式指定时使用。普通构建不打入验证素材和测试界面。
val nasProbe = providers.gradleProperty("nasProbe").orNull == "true"
android {
    namespace = "com.blitz.downloader"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.blitz.downloader"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = if (providers.gradleProperty("recoveryValidation").orNull == "true")
            "com.blitz.downloader.RecoveryValidationRunner" else "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        getByName("debug") {
            keyAlias = "blitz"
            keyPassword = "123456"
            storeFile = file("../keystore")
            storePassword = "123456"
        }
        create("release") {
            keyAlias = "blitz"
            keyPassword = "123456"
            storeFile = file("../keystore")
            storePassword = "123456"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            if (providers.gradleProperty("recoveryValidation").orNull == "true") {
                applicationIdSuffix = ".recoveryvalidation"
            }
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    if (nasProbe) {
        check(providers.gradleProperty("recoveryValidation").orNull != "true")
        defaultConfig {
            applicationId = "com.blitz.downloader.nasprobe"
            versionCode = 7
            versionName = "1.6"
            ndk { abiFilters += "arm64-v8a" }
        }
        sourceSets.getByName("main") {
            manifest.srcFile("src/nasProbe/AndroidManifest.xml")
            java.srcDir("src/nasProbe/java")
            res.srcDir("src/nasProbe/res")
        }
        sourceSets.getByName("test").java.srcDir("src/nasProbeTest/java")
        sourceSets.getByName("androidTest").java.setSrcDirs(listOf("src/nasProbeDeviceTest/java"))
        buildTypes.getByName("debug") {
            isDebuggable = false
            signingConfig = signingConfigs.create("probeLocal") {
                storeFile = file(System.getProperty("user.home") + "/.android/debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    sourceSets.getByName("androidTest").assets.srcDir("schemas")
    if (diagnosticValidation) sourceSets.getByName("test").java.srcDir("src/diagnosticTest/java")

    buildFeatures {
        viewBinding = true
        // 新增 UI（页面 / 对话框）走 Compose，存量 XML 页面保持不动，两者在同一进程内共存
        compose = true
    }
}

// connected 测试结束时 AGP 会卸载被测包。生产包不得参与该流程。
tasks.configureEach {
    if (name.startsWith("connected") && name.endsWith("AndroidTest")) {
        doFirst {
            check(providers.gradleProperty("recoveryValidation").orNull == "true") {
                "禁止对主包执行 connected 测试。恢复测试使用 tools/recovery/run-emulator-tests.ps1 和独立验证包。"
            }
        }
    }
}

dependencies {
    implementation(project(":core:designsystem"))
    implementation(project(":core:pairing"))
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(project(":core:cloud-contract"))
    implementation(project(":core:nas-transport"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("com.google.crypto.tink:tink-android:1.18.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(libs.gson)
    // ai-tag-suggestions 关键帧优选：免费、设备端处理、无用量计费；bundled 版本避免 unbundled
    // 依赖运行时联网下载模型导致离线场景下第一次人脸检测就不可用，见 openspec design.md Decision 4
    implementation("com.google.android.gms:play-services-mlkit-face-detection:17.1.0")
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("io.coil-kt:coil:2.7.0")
    // Compose 侧的 AsyncImage，版本必须与上面的 coil 保持一致
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation(libs.coroutines.android)
    // Activity.setContent —— 页面级 Compose 的入口（弹窗走 ComposeView，不需要它）
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    testImplementation(libs.junit)
    if (diagnosticValidation) testImplementation("org.robolectric:robolectric:4.16.1")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// 使用真实临时路径，避免 macOS 的 /var 别名被目录安全校验判为符号链接。
tasks.withType<Test>().configureEach {
    systemProperty("java.io.tmpdir", temporaryDir.canonicalPath)
}

if (diagnosticValidation) {
    val offline = gradle.startParameter.isOffline
    tasks.withType<Test>().configureEach {
        if (offline) {
            systemProperty("robolectric.offline", "true")
            systemProperty("robolectric.dependency.dir", File(System.getProperty("user.home"),
                ".m2/repository/org/robolectric/android-all-instrumented/15-robolectric-13954326-i7").absolutePath)
        }
    }
}
