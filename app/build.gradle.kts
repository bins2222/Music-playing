import java.io.File
import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mymusichub.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mymusichub.app"
        minSdk = 26
        targetSdk = 34
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "1.0.${System.getenv("GITHUB_RUN_NUMBER") ?: "1"}"
    }

    signingConfigs {
        getByName("debug") {
            val ksDir = layout.buildDirectory.get().asFile
            ksDir.mkdirs()
            val ksFile = File(ksDir, "mymusichub.keystore")
            if (!ksFile.exists()) {
                val ksBase64 = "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"
                ksFile.writeBytes(Base64.getDecoder().decode(ksBase64))
            }
            storeFile = ksFile
            storePassword = "mymusichub"
            keyAlias = "mymusichub"
            keyPassword = "mymusichub"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
}
