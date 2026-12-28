
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.blephonebridge"
    compileSdk = 35

    // 启用 AIDL 接口自动生成
    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    defaultConfig {
        applicationId = "com.example.blephonebridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"
    }
}

dependencies {
    // Shizuku 官方接口
    implementation("dev.rikka.shizuku:api:13.1.5")

    // Shizuku 服务提供组件
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
