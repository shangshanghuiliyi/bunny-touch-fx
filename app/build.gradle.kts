plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bunnytouch.fx"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bunnytouch.fx"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "2.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("releaseCustom") {
            val ksFile = file("keystore/bunny_release.jks")
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = "bunnyfx_store_2026"
                keyAlias = "bunnyfx"
                keyPassword = "bunnyfx_store_2026"
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val ksFile = file("keystore/bunny_release.jks")
            signingConfig = if (ksFile.exists()) {
                signingConfigs.getByName("releaseCustom")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ""
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")

    // Shizuku SDK (用于免 Root、零触摸拦截运行底层 getevent 进程)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // 轻量级原生 Markdown 渲染引擎（内置紫韵手账风 MD 说明书阅读器，含图片加载支持）
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:image:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-tasklist:4.6.2")

    testImplementation("junit:junit:4.13.2")
}
