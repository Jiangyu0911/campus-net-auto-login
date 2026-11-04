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
        versionCode = 7
        versionName = "1.6"
    }

    signingConfigs {
        // 工程根目录自带 debug.keystore 时优先用它（不依赖 %USERPROFILE%\.android\debug.keystore）；
        // 仓库里不带 keystore，clone 下来会走系统默认调试签名。
        val localKeystore = rootProject.file("debug.keystore")
        if (localKeystore.exists()) {
            getByName("debug") {
                storeFile = localKeystore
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
