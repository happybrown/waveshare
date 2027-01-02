import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 버전: CI에서는 태그(v1.2.3)로 -PappVersion=1.2.3을 넘긴다. 로컬 기본값은 gradle.properties.
val appVersion = (findProperty("appVersion") as String?) ?: "0.0.0"
// major*1_000_000 + minor*1_000 + patch (minor/patch each 0..999): the old
// major*10000+minor*100+patch collided once minor or patch reached 100
// (0.30.0 and 0.29.100 both gave 3000). The new formula stays monotonic over
// every shipped build: the last old-formula release, v0.30.1, was code 3001,
// and v0.30.2 under the new formula is 30002. Keep this formula from now on.
val appVersionCode = appVersion.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }.let {
    it.getOrElse(0) { 0 }.coerceAtLeast(0) * 1_000_000 +
        it.getOrElse(1) { 0 }.coerceIn(0, 999) * 1_000 +
        it.getOrElse(2) { 0 }.coerceIn(0, 999)
}.coerceAtLeast(1)

// Bundle the repo CHANGELOG.md as an asset so Settings can show past changes offline.
//
// v0.26.0 shipped without assets/CHANGELOG.md: passing a Copy TaskProvider to
// assets.srcDir(...) is not wired into AGP 8's asset merge, so the file was never packaged.
// A task with one @OutputDirectory registered through the variant API is merged for real.
abstract class CopyChangelogAsset : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val dir = outputDir.get().asFile
        dir.mkdirs()
        sourceFile.get().asFile.copyTo(File(dir, "CHANGELOG.md"), overwrite = true)
    }
}

val copyChangelog = tasks.register<CopyChangelogAsset>("copyChangelog") {
    sourceFile.set(rootProject.layout.projectDirectory.file("CHANGELOG.md"))
    outputDir.set(layout.buildDirectory.dir("generated/changelogAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyChangelog, CopyChangelogAsset::outputDir)
    }
}

tasks.named("preBuild") { dependsOn(copyChangelog) }

android {
    namespace = "com.waveshare.app"
    compileSdk = 35

    // APK 파일명: WaveShare-<versionName>-<buildType>.apk (예: WaveShare-0.8.0-release.apk)
    base {
        archivesName.set("WaveShare-$appVersion")
    }

    defaultConfig {
        applicationId = "com.waveshare.app"
        minSdk = 22 // Galaxy Tab A6 7.0 (Android 5.1.1) & 10.1 (Android 8.1)
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersion

        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        fun envFirst(vararg names: String): String? =
            names.firstNotNullOfOrNull { name -> System.getenv(name)?.takeIf { it.isNotBlank() } }

        val ksPath = envFirst("WAVESHARE_KEYSTORE_FILE", "KEYSTORE_FILE")
        val ksPass = envFirst("WAVESHARE_KEYSTORE_PASSWORD", "KEYSTORE_PASSWORD")
        val kAlias = envFirst("WAVESHARE_KEY_ALIAS", "KEY_ALIAS")
        val kPass = envFirst("WAVESHARE_KEY_PASSWORD", "KEY_PASSWORD")
        val envPairs = listOf(
            "WAVESHARE_KEYSTORE_FILE / KEYSTORE_FILE" to ksPath,
            "WAVESHARE_KEYSTORE_PASSWORD / KEYSTORE_PASSWORD" to ksPass,
            "WAVESHARE_KEY_ALIAS / KEY_ALIAS" to kAlias,
            "WAVESHARE_KEY_PASSWORD / KEY_PASSWORD" to kPass
        )
        val presentCount = envPairs.count { !it.second.isNullOrBlank() }
        when {
            presentCount == envPairs.size -> {
                val ksFile = file(ksPath!!)
                if (!ksFile.exists()) {
                    throw org.gradle.api.GradleException("KEYSTORE_FILE does not exist: $ksPath")
                }
                create("release") {
                    storeFile = ksFile
                    storePassword = ksPass
                    keyAlias = kAlias
                    keyPassword = kPass
                }
            }
            presentCount > 0 -> {
                val missing = envPairs.filter { it.second.isNullOrBlank() }.joinToString(", ") { it.first }
                throw org.gradle.api.GradleException(
                    "Incomplete release signing configuration. Missing env var(s): $missing"
                )
            }
            else -> {
                logger.warn("WaveShare: No KEYSTORE_* env vars set — release APK will be built UNSIGNED.")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfigs.findByName("release")?.let { signingConfig = it }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // QR pairing (pure Java, API 14+, no Play Services): encode my address as a QR, decode scanned codes.
    implementation("com.google.zxing:core:3.5.3")
    // Built-in viewers (image first; media3 1.8.0 = last version with minSdk 21 for Galaxy Tab A6)
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("io.coil-kt:coil-gif:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation("com.davemorrissey.labs:subsampling-scale-image-view:3.10.0")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    // Media3 1.8.0 is the last release with minSdk 21 (1.9.0 needs 23); works on API 22.
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")
    testImplementation("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
}