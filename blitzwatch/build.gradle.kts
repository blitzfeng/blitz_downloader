import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.attributes.BuildTypeAttr

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.google.devtools.ksp)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// 仅在 Gradle 配置时复用下载器已解析的签名，保留两个应用独立的包名和产物。
evaluationDependsOn(":app")
val downloaderSigning = project(":app").extensions.getByType<ApplicationExtension>().signingConfigs

android {
    sourceSets.getByName("androidTest").assets.srcDir("schemas")
    namespace = "com.blitzfeng.blitzwatch"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.blitzfeng.blitzwatch"
        minSdk = 24
        targetSdk = 36
        versionCode = 3
        versionName = "1.0.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        getByName("debug") { initWith(downloaderSigning.getByName("debug")) }
        create("release") { initWith(downloaderSigning.getByName("release")) }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures { compose = true }
}

// 只复制仓库已有的无声合成样片，不引入下载器模块或其余测试资源。
abstract class PrepareSample : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sample: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun prepare() {
        sample.get().asFile.copyTo(assets.file("video-tap.mp4").get().asFile, overwrite = true)
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    val prepare = tasks.register<PrepareSample>("preparePlaybackSample") {
        sample.set(rootProject.layout.projectDirectory.file("app/src/androidTest/assets/video-tap.mp4"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(prepare, PrepareSample::assets)
}

dependencies {
    implementation(project(":core:designsystem"))
    implementation(project(":core:pairing"))
    // 东看看两个构建类型共用自动适配库，下载器继续解析标准库。
    implementation(project(":core:nas-transport")) {
        attributes {
            attribute(BuildTypeAttr.ATTRIBUTE, objects.named(BuildTypeAttr::class.java, "watch"))
        }
    }
    implementation(project(":core:cloud-contract"))
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    implementation(libs.gson)
    implementation(libs.okhttp)
    implementation(libs.coil.base)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.mockwebserver)
    androidTestImplementation(libs.okhttp.tls)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
