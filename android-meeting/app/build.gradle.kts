plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "kr.moduit.meetingapp"
    compileSdk = 34

    defaultConfig {
        applicationId = "kr.moduit.meetingapp"
        minSdk = 33
        targetSdk = 34
        versionCode = runNumber
        versionName = "0.1.$runNumber"
        // HUBIT 주소는 공개 저장소에 적지 않는다. 비공개 빌드 저장소가 빌드할 때만 넣는다 (공개 빌드는 빈 값 = 시험용)
        buildConfigField("String", "HUBIT_URL", "\"${System.getenv("HUBIT_URL") ?: ""}\"")
    }

    signingConfigs {
        create("shared") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        // 진짜 서명 키: 비공개 빌드 저장소의 비밀값으로만 들어온다 (공개 저장소엔 없음)
        val ks = System.getenv("KEYSTORE_FILE")
        if (!ks.isNullOrBlank()) create("release") {
            storeFile = file(ks)
            storeType = "PKCS12"
            storePassword = System.getenv("KEYSTORE_PASS")
            keyAlias = System.getenv("KEY_ALIAS") ?: "hubit"
            keyPassword = System.getenv("KEYSTORE_PASS")
        }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("shared") }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    androidResources { noCompress += listOf("onnx") }
    testOptions { unitTests.isIncludeAndroidResources = true; unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("com.google.androidbrowserhelper:androidbrowserhelper:2.5.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

tasks.withType<Test>().configureEach {
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = true
        showCauses = true
        events("failed")
    }
}
