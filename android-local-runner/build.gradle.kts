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

val guardAssets = layout.buildDirectory.dir("generated/harness-assets")
val prepareHarness by tasks.registering(Exec::class) {
    inputs.file("prepare-harness.py")
    outputs.file(guardAssets.map { it.file("wkharness-lite.sh") })
    outputs.file(guardAssets.map { it.file("wkharness-lite-gate.sh") })
    commandLine("python3", file("prepare-harness.py"), guardAssets.get().asFile)
}
android.sourceSets.getByName("main").assets.srcDir(guardAssets)
tasks.named("preBuild") { dependsOn(prepareHarness) }
android.sourceSets.getByName("main").java.srcDir("shared")
