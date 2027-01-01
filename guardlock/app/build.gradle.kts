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
        versionCode = 3
        versionName = "2.1"
        buildConfigField("boolean", "TRIAL", "false")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        // Same blocking, but a 2-minute wait and an off switch that always
        // works, to try it out before locking the real one. Installs
        // alongside it as a separate app.
        create("trial") {
            initWith(getByName("release"))
            applicationIdSuffix = ".trial"
            buildConfigField("boolean", "TRIAL", "true")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies { testImplementation("junit:junit:4.13.2") }
