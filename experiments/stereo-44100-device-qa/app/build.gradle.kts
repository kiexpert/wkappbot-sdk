plugins {
    id("com.android.application") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "2.0.20"
}
android {
    namespace = "kr.kivilab.appbot.stereo441qa"
    compileSdk = 34
    defaultConfig {
        applicationId = "kr.kivilab.appbot.stereo441qa"
        minSdk = 29; targetSdk = 34
        versionCode = 1; versionName = "research"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    sourceSets.getByName("debug").java.srcDir(layout.buildDirectory.dir("exact-contract").get().asFile)
}
// No production AppBot Gradle changes. Independent disposable APK only.

androidComponents { beforeVariants(selector().withBuildType("release")) { it.enable=false } }

dependencies { testImplementation("junit:junit:4.13.2") }
