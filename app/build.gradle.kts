plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "vn.ivispeed.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "vn.ivispeed.app"
        minSdk = 26 // Phones from Android 8; head units need AAOS 11 (API 30).
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    // Set by the release workflow, or by hand for a local release build. Without it the APK is unsigned.
    val keystore = System.getenv("RELEASE_KEYSTORE")
    if (keystore != null) {
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
            keyAlias = "release"
            keyPassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
