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
        versionCode = 6
        versionName = "1.5"
    }

    // 工程根目录若放了 debug.keystore 就用它（避免依赖 %USERPROFILE%\.android\debug.keystore），
    // 没有则保持 Android 插件默认的调试签名。生成方式见 README。
    val localDebugKeystore = rootProject.file("debug.keystore")
    if (localDebugKeystore.exists()) {
        signingConfigs {
            getByName("debug") {
                storeFile = localDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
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
