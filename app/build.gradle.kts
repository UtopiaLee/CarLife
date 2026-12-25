plugins {
    id("com.android.application")
}

android {
    namespace = "com.bydsong.carlife"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bydsong.carlife"
        minSdk = 17
        targetSdk = 17
        versionCode = 3
        versionName = "1.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    // 零第三方依赖，确保 Android 4.2.2 (API 17) 极致轻量与 100% 兼容
}
