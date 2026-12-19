plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Independent comparison builds must never replace an existing bookshelf.
val independent = (System.getenv("GITHUB_HEAD_REF")?.takeIf { it.isNotBlank() }
    ?: System.getenv("GITHUB_REF_NAME")) == "codex/whole-book-scan" ||
    providers.gradleProperty("solo").orNull == "true"

android {
    namespace = "app.bookscanner"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.bookscanner"
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 35
        // CI 上用 GitHub 的运行序号作为版本号，保证每次发布都能覆盖安装
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "0").toInt()
        versionCode = 100 + build
        versionName = "1.1.$build"
    }

    defaultConfig.manifestPlaceholders["scannerLabel"] = if (independent) "翻页扫书 · Codex" else "@string/app_name"

    // 固定签名：CI 从仓库 Secret 解出 keystore 并通过环境变量传入。
    // 没有配置时退回 debug 签名（每次 CI 的 debug 签名不同，升级需先卸载）。
    val keystorePath = System.getenv("SIGNING_KEYSTORE_PATH")
    val hasFixedKey = !keystorePath.isNullOrBlank() && file(keystorePath).exists()
    signingConfigs {
        if (hasFixedKey) {
            create("fixed") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "bookscanner"
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: System.getenv("SIGNING_STORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (independent) {
                applicationIdSuffix = ".solo"
                versionNameSuffix = "-solo"
            }
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (hasFixedKey) "fixed" else "debug")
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
        viewBinding = true
    }
}

// 仅影响 JVM 单元测试：CI 的 Temurin 17.0.21 用 C2 编译 PaperWarp 构造函数时崩溃（SIGSEGV，PR #25），
// 该方法改为解释执行。Android 设备用 ART，不受影响。
tasks.withType<Test>().configureEach {
    jvmArgs("-XX:CompileCommand=quiet", "-XX:CompileCommand=exclude,app.bookscanner.backend.PaperWarp::<init>")
}

dependencies {
    implementation("com.google.ai.edge.litert:litert:1.4.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.apache.pdfbox:pdfbox:2.0.32")
    // Bundled Chinese model. Do not substitute a Play Services download.
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")
    val camerax = "1.4.1"

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
}

// Inspect the packaged manifest after dependency merging, before CI publishes it.
val sdkRoot = androidComponents.sdkComponents.sdkDirectory
val toolsVersion = android.buildToolsVersion
val releaseFolder = layout.buildDirectory.dir("outputs/apk/release")
tasks.matching { it.name == "assembleRelease" }.configureEach {
    doLast {
        val binary = if (System.getProperty("os.name").startsWith("Windows")) "aapt.exe" else "aapt"
        val aapt = sdkRoot.get().file("build-tools/$toolsVersion/$binary").asFile
        val apks = releaseFolder.get().asFile.listFiles { f -> f.extension == "apk" }.orEmpty()
        check(apks.isNotEmpty()) { "Missing release APK" }
        for (apk in apks) {
            val process = ProcessBuilder(aapt.path, "dump", "permissions", apk.path)
                .redirectErrorStream(true).start()
            val permissions = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0 && "android.permission.CAMERA" in permissions)
            check("android.permission.INTERNET" !in permissions) { "Unexpected network access" }
            if (independent) {
                val info = ProcessBuilder(aapt.path, "dump", "badging", apk.path)
                    .redirectErrorStream(true).start()
                val data = info.inputStream.bufferedReader().use { it.readText() }
                check(info.waitFor() == 0 && "package: name='app.bookscanner.solo'" in data)
                println("Independent APK verified: app.bookscanner.solo")
            }
            println("Offline APK verified: CAMERA present, INTERNET absent")
        }
    }
}
