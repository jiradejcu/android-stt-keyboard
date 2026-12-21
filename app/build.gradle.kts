import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.voicekb"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.voicekb"
        minSdk = 26
        targetSdk = 35
        // Stamped with the build time, so you can tell on the phone which build is installed
        // (shown at the top of the app and in Settings → Apps), and every build installs as an update.
        val built = LocalDateTime.now()
        versionCode = ((Duration.between(
            LocalDateTime.of(2026, 1, 1, 0, 0), built).toMinutes()) + 1).toInt()
        versionName = "0.1 · built " + built.format(DateTimeFormatter.ofPattern("d MMM HH:mm"))

        // Modern 64-bit ARM phones only. Add "x86_64" to run in the emulator (slow).
        ndk { abiFilters += listOf("arm64-v8a") }

        externalNativeBuild {
            cmake {
                // whisper.cpp is unusably slow when built without optimisation,
                // so the native code is always built in Release mode, even for debug APKs.
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared")
                cppFlags += listOf("-O3")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // Model files are large and already compressed-ish; never put them in the APK.
    androidResources { noCompress += listOf("bin") }

    // Screenshot tests (src/test): render every screen on the JVM with Robolectric.
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
