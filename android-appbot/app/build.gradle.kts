import java.io.File
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Explicit build-time opt-in. Never inferred from debug or emulator instrumentation.
val offlineDictationDir = providers.gradleProperty("wkOfflineDictationJniDir").orNull
val offlineDictationSha = providers.gradleProperty("wkOfflineDictationJniSha256").orNull
val offlineDictationDotprodSha = providers.gradleProperty("wkOfflineDictationDotprodJniSha256").orNull
check((offlineDictationDir == null) == (offlineDictationSha == null)) {
    "Supply the native dictation ABI staging path and its digest together"
}
val wkhushDir = providers.gradleProperty("wkWkHushJniDir").orNull
val wkhushSha = providers.gradleProperty("wkWkHushJniSha256").orNull
check((wkhushDir == null) == (wkhushSha == null)) { "Supply WkHush native path and digest together" }
val wkhushDebugDir = providers.gradleProperty("wkWkHushDebugJniDir").orNull
val wkhushDebugSha = providers.gradleProperty("wkWkHushDebugJniSha256").orNull
check((wkhushDebugDir == null) == (wkhushDebugSha == null)) { "Supply debug WkHush path and digest together" }
val ownerGitRelease = providers.gradleProperty("wkOwnerGitRelease").orNull == "true"
val ownerGitReleaseLibDir = providers.gradleProperty("wkOwnerGitReleaseLibDir").orNull
if (ownerGitRelease) {
    check(!ownerGitReleaseLibDir.isNullOrBlank()) { "Owner Git requires independently verified release JNI binaries" }
    check(System.getenv("ANDROID_VERSION_CODE")?.toIntOrNull()?.let { it > 0 } == true) {
        "Use the established official monotonic APK versionCode"
    }
}

// Only public identifiers, never a token, app secret, or private key. Enable this only
// after live Smart HTTP verification for this dedicated, restricted GitHub App.
val githubOwnerSignInEnabled = providers.gradleProperty("wkGitHubOwnerSignIn").orNull == "true"
fun ownerSignInValue(name: String, pattern: Regex): String {
    if (!githubOwnerSignInEnabled) return ""
    return providers.gradleProperty(name).orNull?.takeIf(pattern::matches)
        ?: error("Missing or invalid public GitHub App setting: $name")
}
val githubOwnerClient = ownerSignInValue("wkGitHubOwnerClientId", Regex("[A-Za-z0-9.]{6,64}"))
val githubOwnerApp = ownerSignInValue("wkGitHubOwnerAppId", Regex("[1-9][0-9]{0,17}"))
val githubOwnerInstallation = ownerSignInValue("wkGitHubOwnerInstallationId", Regex("[1-9][0-9]{0,17}"))
val githubOwnerRepositories = ownerSignInValue("wkGitHubOwnerRepositoryIds", Regex("[1-9][0-9]{0,17}(,[1-9][0-9]{0,17}){0,23}"))
check(!githubOwnerSignInEnabled || ownerGitRelease) { "GitHub App sign-in requires the existing signed Owner Git release" }

android {
    // Unit-test stdout (the allowlist / endpoint proof lines) must be quotable from the CI log.
    testOptions { unitTests.all { it.testLogging.showStandardStreams = true } }

    namespace = "kr.kivilab.appbot"
    compileSdk = 34

    defaultConfig {
        applicationId = "kr.kivilab.appbot"
        minSdk = 26
        targetSdk = 34
        // CI passes the run number here so every published debug/release APK has a
        // strictly increasing versionCode (see android-appbot-build.yml, job build-release-apk);
        // a plain local build with no env var set still works, just always versionCode 1.
        versionCode = System.getenv("ANDROID_VERSION_CODE")?.toIntOrNull() ?: 1
        // versionName = the core version stamped by .github/workflows/scripts/android-core-version.sh into assets/core/manifest.json:
        // <desktop base 7.13>.<patch>.<CI run number>, e.g. 7.13.178.574. A local build with the unstamped manifest keeps 1.0.0.
        versionName = (groovy.json.JsonSlurper().parse(file("src/main/assets/core/manifest.json")) as Map<*, *>)["version"].toString()
        buildConfigField("boolean", "OWNER_GIT_RELEASE", "false")
        buildConfigField("String", "OWNER_GITHUB_CLIENT", "\"\"")
        buildConfigField("String", "OWNER_GITHUB_APP", "\"\"")
        buildConfigField("String", "OWNER_GITHUB_INSTALLATION", "\"\"")
        buildConfigField("String", "OWNER_GITHUB_REPOSITORIES", "\"\"")
        // false everywhere except the `play` build type below (Google Play distribution, see ../PLAY.md).
        buildConfigField("boolean", "PLAY", "false")
        buildConfigField("boolean", "OFFLINE_DICTATION", "false")
    }

    // Release signing: present only when CI decodes ANDROID_RELEASE_KEYSTORE into this path
    // (see .github/workflows/android-appbot-build.yml, job build-release-apk). A plain
    // `gradle assembleRelease` with neither env var set still builds, just unsigned.
    val releaseKeystorePath = System.getenv("ANDROID_RELEASE_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
    if (releaseKeystorePath != null) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("ANDROID_RELEASE_KEY_PASSWORD")
                keyAlias = "release"
                keyPassword = System.getenv("ANDROID_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // A debug build is always signed with a fresh, throwaway key every CI run (and every
            // local machine's own ~/.android/debug.keystore) -- never the stable release key. Same
            // applicationId as release would make Android treat a debug sideload and a later
            // release install as upgrades of the SAME app, which it then refuses outright
            // ("App not installed", no visible reason) the moment their signers ever differ --
            // confirmed on the owner's phone (2026-11-29) and reproduced here: appbot-debug.apk's
            // real signer is "CN=Android Debug, O=Android, C=US", freshly minted every build;
            // appbot-release.apk's is the one stable "CN=AppBot, OU=wkappbot-sdk, O=kiexpert, C=KR"
            // key. A separate applicationId makes debug and release two independent apps that can
            // never collide on signature -- only ever install the release build for anything meant
            // to persist or auto-update.
            applicationIdSuffix = ".debug"
            // Production CI signs BOTH .debug and release with the same persisted
            // repository keystore. No fresh CI debug key once the owner installs
            // a stable build: future .debug upgrades retain Android permissions/data.
            // Secret-free PR builds remain ephemeral testing artifacts only.
            if (releaseKeystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            buildConfigField("boolean", "OFFLINE_DICTATION", (offlineDictationDir != null).toString())
            buildConfigField("boolean", "OWNER_GIT_RELEASE", ownerGitRelease.toString())
            buildConfigField("String", "OWNER_GITHUB_CLIENT", "\"$githubOwnerClient\"")
            buildConfigField("String", "OWNER_GITHUB_APP", "\"$githubOwnerApp\"")
            buildConfigField("String", "OWNER_GITHUB_INSTALLATION", "\"$githubOwnerInstallation\"")
            buildConfigField("String", "OWNER_GITHUB_REPOSITORIES", "\"$githubOwnerRepositories\"")
            isMinifyEnabled = false
            if (releaseKeystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // The Google Play build: a build TYPE (not a flavor, so every debug/release task name and output path the CI relies on stays as is). Same code as
    // release, with BuildConfig.PLAY=true and src/play/: no MANAGE_EXTERNAL_STORAGE / REQUEST_INSTALL_PACKAGES, no core OTA and no APK self-update
    // (updates come via Play only), a prominent accessibility disclosure first, Play Billing, one explicit action per request. Unsigned here:
    // Play app signing and the upload key belong to the owner.
    buildTypes.create("play") {
        initWith(buildTypes.getByName("release"))
        matchingFallbacks += "release"
        buildConfigField("boolean", "PLAY", "true")
        buildConfigField("boolean", "OFFLINE_DICTATION", "false")
        signingConfig = null
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // The bundled cloudflared binary and the exec shell (jniLibs/<abi>/libcloudflared.so and libwksh.so, see
    // .github/workflows/android-appbot-build.yml job fetch-cloudflared) must be real files on
    // disk (extractNativeLibs) so they can be exec'd as child processes, not uncompressed-in-APK mmap targets.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // Package the same dictation engine bytes that the release audit hashes.
            keepDebugSymbols += "**/libwk_dictation_whisper.so"
            keepDebugSymbols += "**/libwk_shorthand_jni.so"
            keepDebugSymbols += "**/libwknohup.so" // a script
            // The shell ships exactly as built (already stripped), so CI can compare its digest.
            keepDebugSymbols += "**/libwksh.so"
            // the runtimes are shipped exactly as downloaded
            keepDebugSymbols += listOf("**/libwknode*.so", "**/libwkpy*.so", "**/libwk{z,ca,sql,cry,ssl,iin,iuc,idt,cxx,grd}.so",
                "**/libpython3.14.so", "**/lib*_python.so")
        }
    }
}

dependencies {
    // Play Billing: only the play build type links it (the direct build verifies a signed license key instead).
    "playImplementation"("com.android.billingclient:billing:7.0.0")
    testImplementation("junit:junit:4.13.2")
    // A real org.json for the JVM unit tests (the Android jar only has throwing stubs).
    testImplementation("org.json:json:20240303")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    // Pinned below 2.10.0: that version onward is compiled against SDK 35 and refuses to link
    // against this project's compileSdk 34 / AGP 8.5.2 (confirmed via a real CI build failure --
    // "requires ... compile against version 35 or later", "requires Android Gradle plugin 8.6.0").
    implementation("androidx.work:work-runtime:2.9.1")

    // Named-tunnel onboarding: the owner-pasted Cloudflare tunnel token is a real external-account
    // secret, not an in-app-generated bearer token -- stored in an EncryptedSharedPreferences file
    // of its own (see NamedTunnelPrefs.kt), separate from the plain "appbot" prefs file everything
    // else in this app already uses.
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // Owner-initiated TLS WebSocket for fixed Cloudflare Worker, with ping and reconnect.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Embedded JS engine for the updatable core (CoreRuntime.kt); QuickJS is not thread safe, so each core owns one thread.
    implementation("app.cash.quickjs:quickjs-android:0.9.2")
    // On-device OCR for a11y_ocr (A11yOcr.kt): the BUNDLED recognition models (Latin, and Korean which also reads Latin) ship inside the APK, so the
    // text of a window that draws its own pixels is read offline, with no model download and no screen data sent anywhere.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")

    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

val guardProject = rootProject.projectDir.resolve("../android-local-runner")
val packagedGuard = layout.buildDirectory.dir("generated/public-harness-assets")
val preparePublicGuard by tasks.registering(Exec::class) {
    val prepareScript = guardProject.resolve("prepare-harness.py")
    inputs.file(prepareScript)
    outputs.file(packagedGuard.map { it.file("wkharness-lite.sh") })
    outputs.file(packagedGuard.map { it.file("wkharness-lite-gate.sh") })
    outputs.file(packagedGuard.map { it.file("wkharness-long.js") })
    commandLine("python3", prepareScript, packagedGuard.get().asFile)
}
// Python and Node on the phone: pinned, sha256-checked downloads plus our two launchers (runtimes/prepare.py).
// arm64 ships in every build; x86_64 only in debug builds, which is what the emulator runs.
val runtimeSources = rootProject.projectDir.resolve("runtimes")
val stagedRuntimes = layout.buildDirectory.dir("generated/runtimes")
val preparePhoneRuntimes by tasks.registering(Exec::class) {
    val sdk = android.sdkDirectory // prepare.py takes the NDK version pinned in runtimes/pins.json from here
    inputs.dir(runtimeSources)
    outputs.dir(stagedRuntimes)
    commandLine("python3", runtimeSources.resolve("prepare.py").path, stagedRuntimes.get().asFile.path, sdk.path,
        "--cache", gradle.gradleUserHomeDir.resolve("caches/wk-runtime-downloads").path)
}
android.sourceSets.getByName("main").jniLibs.srcDir(stagedRuntimes.map { it.dir("arm64/jniLibs") })
android.sourceSets.getByName("main").assets.srcDir(stagedRuntimes.map { it.dir("assets") })
android.sourceSets.getByName("debug").jniLibs.srcDir(stagedRuntimes.map { it.dir("x86_64/jniLibs") })
tasks.named("preBuild") { dependsOn(preparePhoneRuntimes) }

// `nohup` for the exec shell (src/main/shell/nohup.sh). Only a file in the native library folder can be executed.
val shellPrograms = layout.buildDirectory.dir("generated/shell-programs")
val prepareShellPrograms by tasks.registering(Copy::class) {
    for (abi in listOf("arm64-v8a", "x86_64")) from("src/main/shell/nohup.sh") {
        into(abi)
        rename { "libwknohup.so" }
    }
    into(shellPrograms)
}
android.sourceSets.getByName("main").jniLibs.srcDir(shellPrograms)
tasks.named("preBuild") { dependsOn(prepareShellPrograms) }

// The WASI preview1 JS shim is what `exec <name>` runs a $HOME/bin/<name>.wasm with on the phone's node
// (`node:wasi` is blocked under --permission). One source file, staged as the asset wasm/run_wasi_shim.js.
// Resolution order (first existing file wins):
//   1. -PwkWasmShim=<path> or env WKHUSH_WASM_SHIM
//   2. $WKHUSH_PREBUILT_DIR/run_wasi_shim.js, then $WKHUSH_PREBUILT_DIR/wasm/run_wasi_shim.js
//   3. experiments/wk-shorthand-cpp/wasm/run_wasi_shim.js (legacy in-repo source)
//   4. scripts/dictation-native/wasm/run_wasi_shim.js (generic public fallback copy shipped with the app;
//      contains no WkHush code, so the build does not depend on the private wkhush source tree)
fun wasmShimCandidate(path: String): File {
    val f = File(path)
    return if (f.isAbsolute) f else rootProject.projectDir.resolve(path)
}
val wasmShimSource: File = run {
    val tried = mutableListOf<Pair<String, File>>()
    fun add(name: String, path: String?) {
        if (!path.isNullOrBlank()) tried += name to wasmShimCandidate(path)
    }
    add("-PwkWasmShim", providers.gradleProperty("wkWasmShim").orNull)
    add("WKHUSH_WASM_SHIM", System.getenv("WKHUSH_WASM_SHIM"))
    System.getenv("WKHUSH_PREBUILT_DIR")?.takeIf { it.isNotBlank() }?.let { dir ->
        add("WKHUSH_PREBUILT_DIR/run_wasi_shim.js", "$dir/run_wasi_shim.js")
        add("WKHUSH_PREBUILT_DIR/wasm/run_wasi_shim.js", "$dir/wasm/run_wasi_shim.js")
    }
    tried += "experiments/wk-shorthand-cpp/wasm/run_wasi_shim.js" to
        rootProject.projectDir.resolve("../experiments/wk-shorthand-cpp/wasm/run_wasi_shim.js")
    tried += "android-appbot/scripts/dictation-native/wasm/run_wasi_shim.js" to
        rootProject.projectDir.resolve("scripts/dictation-native/wasm/run_wasi_shim.js")
    tried.firstOrNull { it.second.isFile }?.second ?: throw GradleException(
        "No WASI shim (run_wasi_shim.js) found for asset wasm/run_wasi_shim.js. " +
            "Set WKHUSH_WASM_SHIM (or -PwkWasmShim=<path>), ship run_wasi_shim.js in WKHUSH_PREBUILT_DIR, " +
            "or keep android-appbot/scripts/dictation-native/wasm/run_wasi_shim.js. Tried: " +
            tried.joinToString(", ") { "${it.first} (${it.second})" })
}
logger.lifecycle("WASI shim: $wasmShimSource")
val stagedWasmShim = layout.buildDirectory.dir("generated/wasm-shim-assets")
val stageWasmShim by tasks.registering(Copy::class) {
    from(wasmShimSource) { into("wasm") }
    into(stagedWasmShim)
}
android.sourceSets.getByName("main").assets.srcDir(stagedWasmShim)
tasks.named("preBuild") { dependsOn(stageWasmShim) }

// Streaming live words (scripts/dictation-stream/prepare.sh): without these libraries the app keeps the Whisper preview.
providers.gradleProperty("wkDictationStreamLibDir").orNull?.let { directory ->
    check(file(directory).resolve("arm64-v8a/libwk_dictation_stream.so").isFile) { "wkDictationStreamLibDir lacks the bridge" }
    android.sourceSets.getByName("release").jniLibs.srcDir(file(directory))
}

// Offline dictation ships in the existing direct release APK, not in a second package.
offlineDictationDir?.let { directory ->
    val root = file(directory)
    val reviewed = mapOf(
        "arm64-v8a/libwk_dictation_whisper.so" to offlineDictationSha,
        "arm64-v8a/libwk_dictation_whisper_dotprod.so" to offlineDictationDotprodSha,
    )
    check(reviewed.values.all { it != null && it.matches(Regex("[a-f0-9]{64}")) }) { "Missing offline dictation JNI SHA-256" }
    check(root.walkTopDown().filter { it.isFile }
        .map { it.relativeTo(root).invariantSeparatorsPath }.toSet() == reviewed.keys) {
        "Offline dictation staging directory must contain exactly the reviewed ARM64 libraries"
    }
    for ((relative, hash) in reviewed) {
        val bytes = root.resolve(relative).inputStream().use { stream ->
            val md = MessageDigest.getInstance("SHA-256")
            val block = ByteArray(65536)
            while (true) { val n = stream.read(block); if (n < 0) break; md.update(block, 0, n) }
            md.digest()
        }
        check(bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) } == hash) {
            "Offline dictation native library digest differs from the reviewed artifact"
        }
    }
    android.sourceSets.getByName("release").apply {
        jniLibs.srcDir(root)
        manifest.srcFile("src/offlineDictation/AndroidManifest.xml")
        assets.srcDir("src/offlineDictation/assets")
    }
}

// WkHush capture tracker: same reviewed release-only staging and signed APK check.
fun verifiedWkHush(directory: String, digest: String?, abi: String): java.io.File {
    val root = file(directory)
    val relative = "$abi/libwk_shorthand_jni.so"
    check(root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toSet() == setOf(relative))
    val sha = root.resolve(relative).inputStream().use { input ->
        val md = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(65536)
        while (true) { val n = input.read(block); if (n < 0) break; md.update(block, 0, n) }
        md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
    check(sha == digest) { "WkHush native library digest differs from reviewed artifact" }
    return root
}
wkhushDir?.let { android.sourceSets.getByName("release").jniLibs.srcDir(verifiedWkHush(it, wkhushSha, "arm64-v8a")) }
wkhushDebugDir?.let { android.sourceSets.getByName("debug").jniLibs.srcDir(verifiedWkHush(it, wkhushDebugSha, "x86_64")) }

android.sourceSets.getByName("main").java.srcDir(guardProject.resolve("shared"))
android.sourceSets.getByName("main").assets.srcDir(packagedGuard)
tasks.named("preBuild") { dependsOn(preparePublicGuard) }

if (System.getenv("WK_ANDROID_CORE_GUARD_PROOF") == "1") {
    android.defaultConfig.testInstrumentationRunner = "kr.kivilab.appbot.GuardedCoreInstrumentation"
    android.sourceSets.getByName("androidTest").java.srcDir(guardProject.resolve("core-proof"))
}

if (ownerGitRelease) {
    val gitLibs = file(checkNotNull(ownerGitReleaseLibDir))
    val gitNotices = file("${gitLibs.absolutePath}-notices")
    check(listOf("SOURCE.txt", "libgit2-COPYING", "libgit2-AUTHORS", "mbedtls-LICENSE",
        "everest-NOTICE.md", "p256-m-NOTICE.md").all { gitNotices.resolve("native-git/$it").isFile }) {
        "Owner Git release requires the pinned native third-party notices and corresponding source pointers"
    }
    android.sourceSets.getByName("release").jniLibs.srcDir(gitLibs)
    android.sourceSets.getByName("release").assets.srcDir(gitNotices)
}


if (providers.gradleProperty("wkGitHubLoginGuardProof").orNull == "true") {
    check(System.getenv("WK_ANDROID_CORE_GUARD_PROOF") != "1") { "Select a single instrumentation proof" }
    android.defaultConfig.testInstrumentationRunner = "kr.kivilab.appbot.GitHubLoginGuardInstrumentation"
    android.sourceSets.getByName("androidTest").java.srcDir(rootProject.projectDir.resolve("../android-git-proof/github-login-android-proof"))
}

// Disposable archive test: real native code in debug APK, fixture in instrumentation APK only.
if (providers.gradleProperty("wkDictationLocalGitProof").orNull == "true") {
    check(System.getenv("WK_ANDROID_CORE_GUARD_PROOF") != "1" &&
        providers.gradleProperty("wkGitHubLoginGuardProof").orNull != "true" && !ownerGitRelease) {
        "Select only the disposable dictation archive instrumentation"
    }
    val proofLibs = file(checkNotNull(providers.gradleProperty("wkDictationLocalGitProofLibDir").orNull))
    check(proofLibs.resolve("x86_64/libwk_git_android.so").isFile)
    android.sourceSets.getByName("debug").jniLibs.srcDir(proofLibs)
    val visualProof = providers.gradleProperty("wkDictationMultiSourceVisualProof").orNull == "true"
    android.defaultConfig.testInstrumentationRunner = if (visualProof)
        "kr.kivilab.appbot.DictationMultiSourceVisualInstrumentation"
    else "kr.kivilab.appbot.DictationLocalGitInstrumentation"
    android.sourceSets.getByName("androidTest").java.srcDir(rootProject.projectDir.resolve("../android-git-proof/dictation-android-proof"))
}

// Disposable model-path capability proof; no production fixture or model downloads.
if (providers.gradleProperty("wkStreamModelIdentityProof").orNull == "true") {
    check(System.getenv("WK_ANDROID_CORE_GUARD_PROOF") != "1" &&
        providers.gradleProperty("wkGitHubLoginGuardProof").orNull != "true" &&
        providers.gradleProperty("wkDictationLocalGitProof").orNull != "true" && !ownerGitRelease) {
        "Select only the disposable streaming model identity instrumentation"
    }
    android.defaultConfig.testInstrumentationRunner = "kr.kivilab.appbot.StreamModelIdentityInstrumentation"
    android.sourceSets.getByName("androidTest").java.srcDir(rootProject.projectDir.resolve("../android-git-proof/stream-model-platform-proof"))
}
