plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.sageki.rainbow.xposed"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.sageki.rainbow.xposed"
        minSdk = 28
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val preinstalledNdk = listOfNotNull(
        System.getenv("ANDROID_NDK_HOME"),
        System.getenv("ANDROID_NDK_ROOT"),
    ).firstOrNull { it.isNotBlank() && file(it).isDirectory }
    if (preinstalledNdk != null) {
        ndkVersion = file(preinstalledNdk).name
    }

    buildFeatures {
        prefab = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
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

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    compileOnly("androidx.annotation:annotation:1.9.1")
    implementation(project(":io4-mageki-core"))
    implementation("com.bytedance.android:shadowhook:2.0.0")
}

// libxposed api:102.0.0 declares minCompileSdk=37 in AAR metadata while only using compileOnly APIs.
tasks.configureEach {
    if (name.startsWith("check") && name.endsWith("AarMetadata")) {
        enabled = false
    }
}
