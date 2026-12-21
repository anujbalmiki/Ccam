plugins {
    id("com.android.application")
}

android {
    namespace = "dev.ccam"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        // On the Edge 60 Pro the HAL gates the hidden lenses (ultrawide 2, tele 3, logical 4) by package
        // name (vendor.camera.aux.packagelist). Using an allowlisted name opens them in-process, so no
        // Shizuku is needed. shortcut: Moto-only and collides if the real MotCamera3 is ever installed;
        // probe the allowlist per device before reusing this.
        applicationId = "com.motorola.camera3"
        minSdk = 33
        targetSdk = 36
        versionCode = 3
        versionName = "0.3"
        ndk { abiFilters += "arm64-v8a" } // shortcut: arm64 phones only; add ABIs if Ccam ever targets others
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
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
    // Portrait: subject segmentation (Play services model), selfie segmentation as the bundled fallback.
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    testImplementation("junit:junit:4.13.2")
}
