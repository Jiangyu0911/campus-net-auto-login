plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gjq.campuslogin"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.gjq.campuslogin"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "2.2"
    }

    signingConfigs {
        // 用工程内自带的调试签名，避免依赖 %USERPROFILE%\.android\debug.keystore
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 用 debug 签名，方便直接装到手机上；正式发布请换成自己的 keystore
            signingConfig = signingConfigs.getByName("debug")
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
}
