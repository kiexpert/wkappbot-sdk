plugins { id("com.android.application") version "8.5.2" }
android {
    namespace = "kr.kivilab.appbot.runner"
    compileSdk = 34
    defaultConfig {
        applicationId = "kr.kivilab.appbot.runner"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
