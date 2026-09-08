// Top-level build file. Plugin versions are declared here and applied in :app.
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    // Reads app/google-services.json and generates the Firebase config the SDK
    // needs at runtime (project ID, API key, OAuth client).
    id("com.google.gms.google-services") version "4.4.2" apply false
}
