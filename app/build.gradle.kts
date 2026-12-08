plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jay.autorecord"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jay.autorecord"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "3.0"
        // 요즘 폰은 전부 arm64 라서 그것만 넣어 설치 파일 크기를 줄인다
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // 매번 같은 서명으로 빌드해서, 새 버전을 기존 앱 위에 덮어 설치할 수 있게 한다
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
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
    // 폰 안에서 돌아가는 음성 인식 (sherpa-onnx). 빌드할 때 app/libs 로 내려받는다.
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
}
