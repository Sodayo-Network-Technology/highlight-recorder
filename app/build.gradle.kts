plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.highlightrecorder"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.highlightrecorder"
        minSdk = 26
        targetSdk = 35
        // D-112：D-105 第二批上传时文件名显示与复制整合；code 递增以覆盖 1.3.3-d99/17
        versionCode = 18
        versionName = "1.3.4-d112"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val rcKeystoreReady = System.getenv("RC_KEYSTORE_PATH")
        ?.let { file(it).exists() } == true
    if (!rcKeystoreReady) {
        logger.warn(
            "RC signing credentials absent (RC_KEYSTORE_PATH/RC_STORE_PASSWORD/RC_KEY_ALIAS). " +
                "assembleRc will produce an UNSIGNED APK for the Owner to sign; " +
                "formal signing keys must be supplied by the Owner."
        )
    }
    signingConfigs {
        create("rc") {
            // release-CANDIDATE signing, credentials ONLY from the environment
            // (or a local gradle.properties) — never committed. The original
            // rc-candidate key was retired after its keystore+passwords were
            // accidentally committed publicly (ac22356); it must not be reused.
            val ks = System.getenv("RC_KEYSTORE_PATH")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("RC_STORE_PASSWORD") ?: ""
                keyAlias = System.getenv("RC_KEY_ALIAS") ?: ""
                keyPassword = System.getenv("RC_KEY_PASSWORD") ?: System.getenv("RC_STORE_PASSWORD") ?: ""
            }
        }
    }
    buildTypes {
        debug {
            isMinifyEnabled = false
            // isolated-stack integration only: allows http + private hosts
            // (e.g. emulator -> host 10.0.2.2). NEVER enabled in release.
            buildConfigField("boolean", "ALLOW_PRIVATE_BASE_URL", "true")
        }
        create("rc") {
            isMinifyEnabled = false
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // R42：无 Owner 凭据时不引用空的 rc 签名配置——assembleRc 产出
            // 未签名 APK（可交付 Owner 用其自有密钥签名），而不是以
            // "SigningConfig rc is missing required property storeFile" 失败。
            // 有凭据时行为不变（env 注入，密钥永不入仓）。
            signingConfig = if (rcKeystoreReady) signingConfigs.getByName("rc") else null
            buildConfigField("boolean", "ALLOW_PRIVATE_BASE_URL", "false")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // R31-4（GPT 6961641422）：BaseUrlValidator 引用该 BuildConfig 字段，
            // release 此前未定义=compileReleaseKotlin 必败（上游遗留；历史包均走
            // rc 变体故未暴露）。显式 false：发行红线严格 HTTPS+公网不变。
            buildConfigField("boolean", "ALLOW_PRIVATE_BASE_URL", "false")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // 云端上传:持久任务队列(Room+WorkManager)与 Cloudreve V4 协议客户端(OkHttp)
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
