plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "id.nookwatch.camera"
    compileSdk = 35

    defaultConfig {
        applicationId = "id.nookwatch.camera"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            // Old phones are 32- or 64-bit ARM; x86_64 is for the emulator.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = true
        lintConfig = file("lint.xml")
        checkReleaseBuilds = false
    }

    bundle {
        language {
            // Keep both EN and ID strings bundled for in-app language switching.
            enableSplit = false
        }
    }
}

dependencies {
    implementation(libs.okhttp)
    implementation(libs.webrtc)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.okhttp.mockwebserver)
}
