plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.blitzfeng.core.pairing"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
}

dependencies {
    implementation(project(":core:cloud-contract"))
    implementation(libs.gson)
    implementation(libs.okhttp)
    implementation(libs.okhttp.tls)
    implementation(libs.zxing.core)
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
}
