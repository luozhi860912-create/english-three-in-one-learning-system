plugins { id("com.android.application"); id("com.chaquo.python") }
val embeddedFishKey = providers.gradleProperty("FISHTTS_API_KEY").orElse("").get()
val escapedFishKey = embeddedFishKey.replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "com.fishtts.reader.trilingual"
    compileSdk = 36

    sourceSets.getByName("main").assets.exclude("dictionary/study.sqlite3")

    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "com.bxyxg.englishthreeinone.seamless"
        minSdk = 26
        targetSdk = 35
        versionCode = 20
        versionName = "1.0.19"
        buildConfigField("String", "FISHTTS_API_KEY", "\"$escapedFishKey\"")
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    flavorDimensions += "offlineVoice"
    productFlavors {
        create("kokoro") {
            dimension = "offlineVoice"
            versionNameSuffix = "-kokoro-af-bella"
            buildConfigField("String", "ENGLISH_TTS_ENGINE", "\"kokoro\"")
            resValue("string", "app_name", "英语三合一·无缝播放")
        }
        create("kitten") {
            dimension = "offlineVoice"
            versionNameSuffix = "-kitten-voice-3-f"
            buildConfigField("String", "ENGLISH_TTS_ENGINE", "\"kitten\"")
            resValue("string", "app_name", "英语三合一·无缝播放")
        }
    }
    buildTypes {
        create("parallel") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".parallel"
            versionNameSuffix = "-parallel"
            matchingFallbacks += listOf("debug")
            resValue("string", "app_name", "英语三合一学习系统·新版")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
    }
    androidResources { noCompress += listOf("mp3", "wav", "onnx", "bin", "fst", "zip") }
}

chaquopy {
    defaultConfig {
        version = "3.11"
        val pythonExecutable = providers.gradleProperty("pythonExecutable").orNull ?: System.getenv("PYTHON_EXECUTABLE")
        if (!pythonExecutable.isNullOrBlank()) buildPython(pythonExecutable)
    }
}
