import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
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
        buildConfig = true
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

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    // The only dependency that matters for Phase 0.5: LiveKit's Android client SDK.
    // This same SDK later exposes AudioProcessingController.capturePostProcessor,
    // which is where the RNNoise model will be injected in Phase 2.
    implementation("io.livekit:livekit-android:2.28.0")

    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")

    // --- Auth ---------------------------------------------------------------
    // Firebase Auth turns a Google sign-in into a short-lived ID token that our
    // backend verifies against Google's public keys. This is what makes the
    // user's identity trustworthy server-side, so the backend never has to
    // believe an identity claimed in a request body.
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-auth")

    // Push, for ringing an incoming call on a phone that isn't in the app.
    implementation("com.google.firebase:firebase-messaging")

    // Credential Manager is the current way to do Google sign-in on Android;
    // the old GoogleSignInClient API is deprecated.
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    // Needed for suspending Play Services / Firebase Tasks from coroutines.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
}
