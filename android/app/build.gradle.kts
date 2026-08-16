plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.onlyme.call"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.onlyme.call"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.5"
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
