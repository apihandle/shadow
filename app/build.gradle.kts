import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.shadow.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shadow.agent"
        minSdk = 26
        targetSdk = 35
        versionCode = 35
        versionName = "1.5.26"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }


    }

    // Permanent release signing (v1.3.2): CI provides the keystore via
    // env (KEYSTORE_PATH/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD from
    // GitHub Actions Secrets). Absent env -> debug signing fallback so
    // local/PR builds still work. Never commit the keystore/passwords.
    val keystorePath = System.getenv("KEYSTORE_PATH")
    val hasReleaseKeystore = !keystorePath.isNullOrBlank() &&
        File(keystorePath).exists()
    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = File(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-opt-in=kotlin.RequiresOptIn",
            "-Xjvm-default=all"
        )
    }

    // Per-app language (v1.5.8): AGP generates the API 33+
    // locales config from values-hi / values-en; no manual
    // locales_config.xml (would conflict).
    androidResources {
        generateLocaleConfig = true
        // Wake-word model (future drop-in): keep .tflite assets
        // uncompressed so the engine can mmap them via openFd.
        noCompress += listOf("tflite", "lite")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }


    packaging {
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/INDEX.LIST",
                "/META-INF/io.netty.versions.properties"
            )
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = false
            // Robolectric must not download its android-all jar at test
            // runtime (that fetch is flaky on CI and failed all 7
            // Robolectric tests in run #5). Gradle resolves the jar as a
            // normal dependency and the tests read it from a local dir.
            all {
                it.dependsOn(copyRobolectricAndroidAll)
                it.systemProperty("robolectric.offline", "true")
                it.systemProperty(
                    "robolectric.dependency.dir",
                    robolectricDepsDir.get().asFile.absolutePath
                )
            }
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
}

dependencies {
    // AndroidX core and lifecycle
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    // Jetpack Compose (Material 3)
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // Jetpack Glance home-screen widget (v1.5.5). 1.1.1 matches
    // the Compose BOM 2024.12 / Kotlin 2.0.21 toolchain above.
    implementation("androidx.glance:glance-appwidget:1.1.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Coroutines and serialization
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Local settings storage
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Nova Brain (v1.5.19): Room store, text encrypted at rest
    // with an AndroidKeyStore AES-GCM key (brain/ package).
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Gemini Live WebSocket transport
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // EncryptedSharedPreferences (Keystore) for the user's Gemini API key.
    // v1.5.6: legacy fallback only; primary store is the AndroidKeyStore
    // AES/GCM vault in DataStore (security/KeystoreVault.kt).
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // CameraX RAM-only lens (v1.5.6). 1.4.1 matches compileSdk 35 /
    // Kotlin 2.0.21 / AGP 8.7.3.
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")

    // On-device OCR (v1.5.7): UNBUNDLED Play Services ML Kit
    // Text Recognition v2 — Latin + Devanagari (Hindi). Models
    // download via Play Services; NOT the heavy bundled
    // com.google.mlkit:text-recognition artifacts.
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.2")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-devanagari:16.0.2")

    // Per-app language (v1.5.8): AppCompatActivity hosts +
    // AppCompatDelegate.setApplicationLocales (API 26-35).
    implementation("androidx.appcompat:appcompat:1.7.0")

    // Zero-permission QR scanner (v1.5.8): Play Services code
    // scanner UI; Nova never requests CAMERA for QR.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")

    // Baseline Profile installer (v1.5.8) + curated
    // src/main/baseline-prof.txt for cold start / Home / Mini Orb.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    // On-device "Hey Nova" wake word (model NOT bundled yet;
    // engine reports ModelMissing and never starts the mic
    // until hey_nova_int8.tflite ships in assets). 2.17.0 is
    // the latest known stable with 16 KB page-aligned native
    // libs and universal armeabi-v7a + arm64-v8a; jniLibs
    // useLegacyPackaging=false is already set above.
    implementation("org.tensorflow:tensorflow-lite:2.17.0")

    // BiometricPrompt opt-in lock (v1.5.6). FragmentActivity host.
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")

    // Spring physics for the accessibility micro-pointer overlay
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(composeBom)
}

// SDK 35 android-all jar for Robolectric 4.14.1, matching targetSdk 35.
// Bump this version together with the Robolectric version above.
val robolectricAndroidAll by configurations.creating
val robolectricDepsDir = layout.buildDirectory.dir("robolectric-deps")
val copyRobolectricAndroidAll by tasks.registering(Copy::class) {
    from(robolectricAndroidAll)
    into(robolectricDepsDir)
}

dependencies {
    robolectricAndroidAll(
        "org.robolectric:android-all-instrumented:15-robolectric-12650502-i7"
    )
}
