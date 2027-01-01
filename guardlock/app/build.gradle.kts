plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Companion to ContentGuard, never a replacement for it: different package
// id, no access to (or need for) ContentGuard's release key. Release builds
// come out unsigned on purpose.
android {
    namespace = "com.contentguard.lock"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.contentguard.lock"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies { testImplementation("junit:junit:4.13.2") }
