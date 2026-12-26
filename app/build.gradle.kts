plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.kevin.evcarhud"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        // Tên gói riêng: cài song song với bản EVCarHUD cũ, không đè mất bản cũ
        applicationId = "com.evcarhud.lane"
        minSdk = 29
        // Giữ 36: nhắm 37 thì Android 17 chặn mạng nội bộ (camera Wi-Fi, box) tới khi người dùng cho phép
        // (máy thử Android 17 chưa nối được cam và box). Nhắm 36 thì Android tự cho qua quyền INTERNET.
        // Muốn lên 37 phải khai báo và xin ACCESS_LOCAL_NETWORK (AndroidHost.kt đã có sẵn phần xin).
        targetSdk = 36
        // Mỗi lần build trên GitHub tăng số phiên bản (Play Store bắt buộc versionCode mới cho mỗi lần tải lên)
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "2.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Khoá debug cố định trong repo: APK build trên GitHub và build ở máy nhà cài đè lên nhau được (giữ cài đặt, key HERE)
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            // Máy OPPO từng báo "APK contains no signature files": ký đủ cả kiểu cũ lẫn kiểu mới
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
        // Khoá tải lên Play Store: chỉ có khi CI có secret PLAY_KEYSTORE_B64 / PLAY_KEY_PASS (không để trong repo công khai)
        if (System.getenv("PLAY_KEY_PASS") != null) {
            create("upload") {
                storeFile = file(System.getenv("PLAY_KEYSTORE") ?: "upload.jks")
                storePassword = System.getenv("PLAY_KEY_PASS")
                keyAlias = "upload"
                keyPassword = System.getenv("PLAY_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            if (System.getenv("PLAY_KEY_PASS") != null) signingConfig = signingConfigs.getByName("upload")
            optimization {
                // Tạm tắt rút gọn mã cho bản Play thử nghiệm (ONNX Runtime dùng reflection)
                enable = false
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }

    androidResources { noCompress += "onnx" }

    // Test dựng được giao diện Compose trên máy build
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { it.testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}



dependencies {
    // Đọc webcam / camera USB chuẩn UVC qua OTG (Maven Central) cho máy không hỗ trợ camera ngoài qua Camera2
    implementation("com.herohan:UVCAndroid:1.0.13")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.onnxruntime.android.qnn)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    testImplementation(libs.junit)
    // Chạy bộ tính khoảng cách / cảnh báo trên máy build, không cần điện thoại
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}