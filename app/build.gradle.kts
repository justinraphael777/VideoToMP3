plugins {
    id("com.android.application")
}

android {
    namespace = "com.justin.vid2mp3"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.justin.vid2mp3"
        minSdk = 29          // Android 10+
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key so the APK installs straight away.
            // Swap in your own keystore before publishing anywhere.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // Google's official media library: reads AVI/MKV/MOV/etc. and converts to MP4
    val media3 = "1.8.0"
    implementation("androidx.media3:media3-transformer:$media3")
    implementation("androidx.media3:media3-common:$media3")
}
