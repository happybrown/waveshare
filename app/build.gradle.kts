plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 버전: CI에서는 태그(v1.2.3)로 -PappVersion=1.2.3을 넘긴다. 로컬 기본값은 gradle.properties.
val appVersion = (findProperty("appVersion") as String?) ?: "0.0.0"
val appVersionCode = appVersion.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }.let {
    it.getOrElse(0) { 0 } * 10000 + it.getOrElse(1) { 0 } * 100 + it.getOrElse(2) { 0 }
}.coerceAtLeast(1)

// Bundle the repo CHANGELOG.md as an asset so Settings can show past changes offline.
val copyChangelog by tasks.registering(Copy::class) {
    from(rootProject.file("CHANGELOG.md"))
    into(layout.buildDirectory.dir("generated/changelogAssets"))
}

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

    sourceSets {
        getByName("main") {
            assets.srcDir(copyChangelog)
        }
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