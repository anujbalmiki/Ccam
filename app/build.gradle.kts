plugins {
    id("com.android.application")
}

android {
    namespace = "dev.vcam"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "dev.vcam"
        minSdk = 33
        targetSdk = 36
        versionCode = 2
        versionName = "0.2"
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val shizuku = "13.1.5"
    implementation("dev.rikka.shizuku:api:$shizuku")
    implementation("dev.rikka.shizuku:provider:$shizuku")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
}
