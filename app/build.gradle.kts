plugins {
    id("com.android.application")
}

android {
    namespace = "com.vntrinhduyet.tv"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.vntrinhduyet.tv"
        minSdk = 24
        targetSdk = 35
        versionCode = 15
        versionName = "1.7.0"
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("keystore/vntrinhduyet-release.jks")
            storePassword = System.getenv("RELEASE_STORE_PASSWORD") ?: "vntrinhduyet2026"
            keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: "vntrinhduyet"
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD") ?: "vntrinhduyet2026"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("info.guardianproject:tor-android:0.4.9.18.1")
    implementation("com.netzarchitekten:IPtProxy:5.10.0")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-datasource:1.5.1")

    testImplementation("junit:junit:4.13.2")
}
