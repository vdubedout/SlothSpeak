plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.slothspeak"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.slothspeak"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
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
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // sherpa-onnx bundles the only ONNX Runtime copy in the APK. The
        // wake-word JNI library comes from app/src/main/jniLibs and is built
        // against the same 1.28.2 runtime.
        jniLibs {
            // Only the JNI wrapper is used by the app; the C/C++ API
            // libraries add ~24 MB across ABIs and are not needed.
            excludes += setOf(
                "**/libsherpa-onnx-c-api.so",
                "**/libsherpa-onnx-cxx-api.so"
            )
        }
    }
}

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2026.02.00")
    implementation(composeBom)

    // Compose
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Activity & Lifecycle
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-service:2.7.0")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.7.7")

    // Core
    implementation("androidx.core:core-ktx:1.12.0")

    // SAF folder import for on-device models
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Networking - OkHttp + Retrofit
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-moshi:2.9.0")

    // Moshi JSON (codegen only — reflection adapter breaks under R8)
    implementation("com.squareup.moshi:moshi:1.15.0")
    ksp("com.squareup.moshi:moshi-kotlin-codegen:1.15.0")

    // Tar.bz2 extraction for the on-demand Piper TTS voice archives
    implementation("org.apache.commons:commons-compress:1.27.1")

    // Room Database
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    ksp("androidx.room:room-compiler:2.7.1")

    // Security - Encrypted SharedPreferences
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Silero VAD (Voice Activity Detection)
    implementation("com.github.gkonovalov.android-vad:silero:2.0.10") {
        // We supply the ONNX Runtime build that matches sherpa-onnx (1.28.2).
        exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime-android")
    }

    // ONNX Runtime Java API + JNI — for openWakeWord on-device detection.
    // Pinned to 1.28.2 to match the ONNX Runtime build bundled with
    // sherpa-onnx 2.0.2 (mixing versions fails to resolve OrtGetApiBase).
    implementation(files("libs/onnxruntime-android-1.28.2.jar"))

    // sherpa-onnx — on-device streaming STT (Nemotron 3.5 multilingual)
    // Vendored AAR: sherpa-onnx does not publish to Maven Central. It also
    // supplies libonnxruntime.so (1.28.2); the Java/WakeWord JNI libs live in
    // app/src/main/jniLibs.
    implementation(files("libs/sherpa-onnx-2.0.2.aar"))

    // Text frontend for Piper VITS voices. sherpa-onnx >= 2.0 dropped its
    // built-in espeak-ng, so text must be phonemized by piper-phonemize and
    // handed to the engine as GenerationConfig.phonemeCodepoints.
    implementation("com.github.csukuangfj.piper-phonemize:piper-phonemize:v1.6.1")
    // Markdown rendering (Compose Material 3 + syntax-highlighted code blocks + Coil 3 images)
    implementation("com.mikepenz:multiplatform-markdown-renderer:0.38.1")
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.38.1")
    implementation("com.mikepenz:multiplatform-markdown-renderer-code:0.38.1")
    implementation("com.mikepenz:multiplatform-markdown-renderer-coil3:0.38.1")

    // Coil 3 image loading (backed by OkHttp for SSRF-hardened external image fetching)
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")

    // Test dependencies
    testImplementation("org.robolectric:robolectric:4.18")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-junit-rule:1.79.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("androidx.test:core:1.6.1")

    // Instrumentation smoke test for the on-device STT model (real phone)
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
}
