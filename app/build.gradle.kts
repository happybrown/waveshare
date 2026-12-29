plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 버전의 단일 출처: versionName과 APK 파일명이 항상 같은 값을 쓴다.
val appVersionName = "0.7.0"

android {
    namespace = "com.waveshare.app"
    compileSdk = 35

    // APK 파일명: WaveShare-<versionName>-<buildType>.apk (예: WaveShare-0.7.0-release.apk)
    base {
        archivesName.set("WaveShare-$appVersionName")
    }

    defaultConfig {
        applicationId = "com.waveshare.app"
        minSdk = 22 // Galaxy Tab A6 7.0 (Android 5.1.1) & 10.1 (Android 8.1)
        targetSdk = 35
        versionCode = 10
        versionName = appVersionName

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
    testImplementation("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
}
