plugins {
    // AGP 9 は Kotlin を内蔵しているので org.jetbrains.kotlin.android は不要
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.rin.audioeditor"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.rin.audioeditor"
        minSdk = 33
        targetSdk = 35
        versionCode = 11
        versionName = "2.6"
        // yt-dlp（Python）を同梱するのでサイズが大きい。手元のスマホ（arm64）用だけ入れる
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        release {
            // 個人利用なので debug 鍵で署名する。解析処理を速くするため debuggable ではない release を使う
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        // yt-dlp・ffmpeg・python は lib*.so を実行ファイルとして直接起動するので、展開してインストールする
        jniLibs { useLegacyPackaging = true }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")
    // YouTube などからのダウンロード（yt-dlp + ffmpeg の Android 版）
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    // MP3 エンコーダ（LAME の Java 移植）。javax.sound 依存の LameEncoder は使わず、内部 API を直接呼ぶ
    implementation("de.sciss:jump3r:1.0.5")

    testImplementation("junit:junit:4.13.2")
}

// 実ファイルでの確認用: ./gradlew test -Did3.real=パス
tasks.withType<Test>().configureEach {
    System.getProperty("id3.real")?.let { systemProperty("id3.real", it) }
}
