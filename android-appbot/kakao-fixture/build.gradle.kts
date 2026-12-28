// CI-only fixture: a stand-in that carries KakaoTalk's package name so the read-only kakao_* tools can be proven on the
// emulator without the real app. Debug build only, never published, installed only by the emulator check (separate uid).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "kr.kivilab.appbot.kakaofixture"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.kakao.talk"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "fixture"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
}
