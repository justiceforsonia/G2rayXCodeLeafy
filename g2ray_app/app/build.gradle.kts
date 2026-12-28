import org.gradle.api.tasks.testing.Test
import com.g2ray.gradle.VerifyHevBundleTask
import com.g2ray.gradle.VerifyLibXrayBuildContractTask
import com.g2ray.gradle.VerifyLibXrayBundleTask
import com.g2ray.gradle.VerifyPersistedJsonSchemaTask
import com.g2ray.gradle.VerifyRemoteHelperTask
import com.android.build.api.artifact.SingleArtifact

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val libXrayAar = file("libs/libXray.aar")
val libXrayPropertiesFile = file("libs/libXray.properties")
val libXrayBuildScript = rootProject.file("scripts/build-libxray-aar.ps1")
val libXrayControllerPatch = rootProject.file("scripts/patches/libxray-android-controller.patch")
val libXrayObserverPatch = rootProject.file("scripts/patches/xray-observer-detached-snapshot.patch")
val libXrayMeasurePatch = rootProject.file("scripts/patches/libxray-measure-status.patch")
val libXrayXhttpPatch = rootProject.file("scripts/patches/xray-xhttp-upstream-races-5ca.patch")
val libXrayXhttpClosePatch = rootProject.file("scripts/patches/xray-xhttp-close-error-5ca.patch")
val libXrayWebSocketPatch = rootProject.file("scripts/patches/xray-websocket-integrity-5ca.patch")
val libXrayVlessCancelPatch = rootProject.file("scripts/patches/xray-vless-cancel-5ca.patch")
val libXrayXhttpLifecyclePatch = rootProject.file("scripts/patches/xray-xhttp-lifecycle-5ca.patch")
val libXrayResponsivenessPatch = rootProject.file("scripts/patches/xray-responsiveness-5ca.patch")
val hevMetadataFile = file("libs/hev.properties")
val hevJniLibsDirectory = file("src/main/jniLibs")
val remoteHelperDirectory = file("libs/remote")
val releaseKeystorePath = System.getenv("G2RAY_RELEASE_KEYSTORE")?.trim().orEmpty()
val releaseStorePassword = System.getenv("G2RAY_RELEASE_STORE_PASSWORD")?.trim().orEmpty()
val releaseKeyAlias = System.getenv("G2RAY_RELEASE_KEY_ALIAS")?.trim().orEmpty()
val releaseKeyPassword = System.getenv("G2RAY_RELEASE_KEY_PASSWORD")?.trim().orEmpty()
val releaseSigningConfigured = releaseKeystorePath.isNotEmpty() &&
    releaseStorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty() &&
    file(releaseKeystorePath).isFile

val projectRoot = rootProject.projectDir.parentFile
val releaseRepository = providers.fileContents(rootProject.layout.projectDirectory.file("../mobile-release-repo.txt"))
    .asText.get().trim()
check(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/G2rayXCodeLeafy").matches(releaseRepository)) {
    "Invalid mobile release repository"
}
fun checkoutGitOutput(vararg arguments: String): String? = runCatching {
    val git = providers.exec {
        workingDir(projectRoot)
        commandLine(listOf("git") + arguments)
        isIgnoreExitValue = true
    }
    if (git.result.get().exitValue == 0) git.standardOutput.asText.get().trim() else null
}.getOrNull()

val buildRevision = if (projectRoot.resolve(".git").exists()) {
    val revision = checkoutGitOutput("rev-parse", "--verify", "HEAD")
        ?.takeIf { Regex("[0-9a-f]{40}").matches(it) }
    revision?.let {
        val changes = checkoutGitOutput("status", "--porcelain", "--", "g2ray_app", "mobile-release-repo.txt")
        when {
            changes == null -> ""
            changes.isNotEmpty() -> "$it-local"
            else -> it
        }
    }.orEmpty()
} else ""

android {
  namespace = "com.g2ray.client"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  signingConfigs {
    if (releaseSigningConfigured) {
      create("release") {
        storeFile = file(releaseKeystorePath)
        storePassword = releaseStorePassword
        keyAlias = releaseKeyAlias
        keyPassword = releaseKeyPassword
      }
    }
  }

  defaultConfig {
    applicationId = "com.g2ray.client"
    minSdk = 24
    targetSdk = 36
        versionCode = 9
        versionName = "1.2.6"
        buildConfigField("String", "PROJECT_SOURCE_REVISION", "\"$buildRevision\"")
        buildConfigField("String", "PROJECT_RELEASE_REPOSITORY", "\"$releaseRepository\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
  }
    // Android runs a bundled program only if it was unpacked next to the native libraries.
    packaging { jniLibs { useLegacyPackaging = true } }
    sourceSets.getByName("main") { jniLibs.directories.add(remoteHelperDirectory.path) }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.zxing.embedded)
    implementation(libs.zxing.core)

    // Networking
    implementation(libs.retrofit)
    implementation(libs.converter.moshi)
    implementation(libs.moshi.kotlin)
    implementation(libs.okhttp)
    implementation(libs.logging.interceptor)
    implementation(libs.kotlinx.coroutines.android)
    if (libXrayAar.exists()) {
        implementation(files(libXrayAar))
    }

    testImplementation(libs.junit)
    testImplementation(libs.androidx.core)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.minidns.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.runner)
    androidTestImplementation(libs.androidx.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

val enabledRobolectricSdks = providers.gradleProperty("robolectricSdks")
val configFixtureDirectory = providers.systemProperty("g2ray.configFixtureDir").orNull?.let { file(it) }
tasks.withType<Test>().configureEach {
    // Optional local SDK selection; CI exercises every declared SDK by default.
    enabledRobolectricSdks.orNull?.let { systemProperty("robolectric.enabledSdks", it) }
    if (name == "testDebugUnitTest") {
        configFixtureDirectory?.let { directory ->
            // Cached JUnit results must also restore the pinned-core validator's fixtures.
            systemProperty("g2ray.configFixtureDir", directory.absolutePath)
            outputs.dir(directory).withPropertyName("vpnConfigFixtures")
        }
    }
}

val verifyLibXrayBuildContract = tasks.register<VerifyLibXrayBuildContractTask>("verifyLibXrayBuildContract") {
    group = "verification"
    description = "Verifies that the production libXray builder uses a pinned, attested toolchain."
    buildScript.set(libXrayBuildScript)
    controllerPatch.set(libXrayControllerPatch)
    observerPatch.set(libXrayObserverPatch)
    measurePatch.set(libXrayMeasurePatch)
    xhttpPatch.set(libXrayXhttpPatch)
    xhttpClosePatch.set(libXrayXhttpClosePatch)
    webSocketPatch.set(libXrayWebSocketPatch)
    vlessCancelPatch.set(libXrayVlessCancelPatch)
    xhttpLifecyclePatch.set(libXrayXhttpLifecyclePatch)
    responsivenessPatch.set(libXrayResponsivenessPatch)
}

val verifyBundledCore = tasks.register<VerifyLibXrayBundleTask>("verifyBundledCore") {
    group = "verification"
    description = "Requires a bundled libXray AAR whose SHA-256 matches its pinned metadata."
    aarFile.set(libXrayAar)
    metadataFile.set(libXrayPropertiesFile)
    controllerPatch.set(libXrayControllerPatch)
    observerPatch.set(libXrayObserverPatch)
    measurePatch.set(libXrayMeasurePatch)
    xhttpPatch.set(libXrayXhttpPatch)
    xhttpClosePatch.set(libXrayXhttpClosePatch)
    webSocketPatch.set(libXrayWebSocketPatch)
    vlessCancelPatch.set(libXrayVlessCancelPatch)
    xhttpLifecyclePatch.set(libXrayXhttpLifecyclePatch)
    responsivenessPatch.set(libXrayResponsivenessPatch)
    required.set(true)
}

// Source-only CI may run unit tests without the AAR. If a library is present,
// verify it before compiling, and always require it when packaging an APK/AAB.
if (libXrayAar.isFile) {
    tasks.named("preBuild").configure { dependsOn(verifyBundledCore) }
}

val verifyHevBundle = tasks.register<VerifyHevBundleTask>("verifyHevBundle") {
    group = "verification"
    description = "Verifies every bundled HEV ABI against pinned build metadata."
    jniLibsDirectory.set(hevJniLibsDirectory)
    metadataFile.set(hevMetadataFile)
}

val verifyRemoteHelper = tasks.register<VerifyRemoteHelperTask>("verifyRemoteHelper") {
    group = "verification"
    description = "Requires the Codespace update helper built from exactly the current sources."
    helperDirectory.set(remoteHelperDirectory)
    metadataFile.set(file("libs/remote.properties"))
    sourceDirectory.set(rootProject.file("scripts/remote-helper"))
}

val verifyReleasePersistenceSchema = tasks.register<VerifyPersistedJsonSchemaTask>("verifyReleasePersistenceSchema") {
    group = "verification"
    description = "Checks that R8 preserves the reflection-based saved account/profile JSON schema."
}

androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    val r8Mapping = variant.artifacts.get(SingleArtifact.OBFUSCATION_MAPPING_FILE)
    verifyReleasePersistenceSchema.configure {
        mappingFile.set(r8Mapping)
        seedsFile.set(layout.file(r8Mapping.map { it.asFile.resolveSibling("seeds.txt") }))
        usageFile.set(layout.file(r8Mapping.map { it.asFile.resolveSibling("usage.txt") }))
    }
}

tasks.register("assembleFunctionalDebug") {
    group = "build"
    description = "Builds a debug APK only after verifying that the functional VPN core is bundled."
    dependsOn(verifyBundledCore, verifyHevBundle, verifyRemoteHelper, verifyLibXrayBuildContract, "assembleDebug")
}

tasks.matching { it.name == "assembleDebug" }.configureEach {
    dependsOn(verifyBundledCore, verifyHevBundle, verifyRemoteHelper, verifyLibXrayBuildContract)
}

tasks.matching { it.name == "packageDebug" }.configureEach {
    dependsOn(verifyBundledCore, verifyHevBundle, verifyRemoteHelper, verifyLibXrayBuildContract)
}

tasks.named("check") {
    dependsOn(verifyLibXrayBuildContract, verifyHevBundle)
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    group = "verification"
    description = "Requires a configured signing key for Android release artifacts."
    val signingConfigured = releaseSigningConfigured
    doLast {
        check(signingConfigured) {
            "Release signing is not configured. Set G2RAY_RELEASE_KEYSTORE, " +
                "G2RAY_RELEASE_STORE_PASSWORD, G2RAY_RELEASE_KEY_ALIAS, and " +
                "G2RAY_RELEASE_KEY_PASSWORD before publishing an Android release."
        }
    }
}

tasks.matching {
    it.name in setOf("assembleRelease", "bundleRelease", "packageRelease", "signReleaseBundle")
}.configureEach {
    dependsOn(verifyReleaseSigning, verifyBundledCore, verifyHevBundle, verifyRemoteHelper, verifyLibXrayBuildContract, verifyReleasePersistenceSchema)
}
