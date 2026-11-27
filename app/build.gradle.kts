plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.royalalignment.p38probe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.royalalignment.p38probe"
        minSdk = 26
        // 34, чтобы на Android 15 не включался принудительный edge-to-edge:
        // интерфейс простой и рисуется программно, без AndroidX.
        targetSdk = 34
        versionCode = 2
        versionName = "0.2"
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
