plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.melvin.sonarlab"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.melvin.sonarlab"
        minSdk = 33
        targetSdk = 34
        versionCode = 3
        versionName = "0.3"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(files("libs/glyph-sdk.aar"))
    testImplementation("junit:junit:4.13.2")
}
