plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.onlyme.call"
    compileSdk = 35
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "com.onlyme.call"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.5"

        // Dev-time choice: both test handsets are arm64, and rnnoise_data.c is
        // ~76 MB of weight tables, so building a single ABI roughly halves the
        // native build. Add armeabi-v7a before shipping to older 32-bit devices.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        viewBinding = true
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }
}

dependencies {
    // The only dependency that matters for Phase 0.5: LiveKit's Android client SDK.
    // This same SDK later exposes AudioProcessingController.capturePostProcessor,
    // which is where the RNNoise model will be injected in Phase 2.
    implementation("io.livekit:livekit-android:2.28.0")

    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
}
