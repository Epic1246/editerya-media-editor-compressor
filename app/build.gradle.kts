plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
}

val localCustomFfmpegAarFile = file("libs/ffmpeg-kit-custom-arm64-gpl.aar")
val sharedFfmpegAarDir = providers.gradleProperty("EDITERYA_FFMPEG_AAR_DIR").orNull
  ?: "${System.getProperty("user.home")}/.android/libs"
val customFfmpegAarFile = if (localCustomFfmpegAarFile.isFile) {
  localCustomFfmpegAarFile
} else {
  file("$sharedFfmpegAarDir/ffmpeg-kit-custom-arm64-gpl.aar")
}
val customFfmpegInfoFile = file("${customFfmpegAarFile.path}.info.txt")
val requireCustomFfmpeg =
  providers.gradleProperty("requireCustomFfmpeg").orNull.equals("true", ignoreCase = true)
val useCustomSimdFfmpeg = customFfmpegAarFile.isFile && customFfmpegAarFile.length() > 1_000_000L
if (requireCustomFfmpeg && !useCustomSimdFfmpeg) {
  throw GradleException(
    "FATAL: -PrequireCustomFfmpeg=true was set, but ${customFfmpegAarFile.path} is missing or invalid " +
      "(size=${if (customFfmpegAarFile.isFile) customFfmpegAarFile.length() else -1}). " +
      "Refusing to fall back to Maven FFmpegKit 8.1.9!"
  )
}
logger.lifecycle(
  "[ffmpeg-engine] Active engine: " +
    if (useCustomSimdFfmpeg) "FFmpegKit Next · ARM64-O3 (${customFfmpegAarFile.name})"
    else "Maven FFmpegKit 8.1.9 (local preview fallback)"
)
val customAarBundlesSmartException =
  useCustomSimdFfmpeg &&
    customFfmpegInfoFile.isFile &&
    customFfmpegInfoFile.readText().contains("bundles_smart_exception=true")
val customAarBundlesLibplacebo =
  useCustomSimdFfmpeg &&
    customFfmpegInfoFile.isFile &&
    customFfmpegInfoFile.readText().contains("libplacebo_enabled=true")
val sherpaOnnxAarFile = file("libs/sherpa-onnx-static-link-onnxruntime-2.0.3.aar")
if (!sherpaOnnxAarFile.isFile || sherpaOnnxAarFile.length() < 1_000_000L) {
  throw GradleException(
    "FATAL: Missing ${sherpaOnnxAarFile.path} (Sherpa-ONNX v2.0.3 static-link ARM64 AAR for Parakeet Ultra / Qwen3-ASR / Silero VAD)."
  )
}
logger.lifecycle("[ai-subtitle-engine] Balbal-v2-Manas + Parakeet Ultra + Qwen3-ASR + Silero VAD + Smart-Turn v3 + Hy-MT3-1.8B (LiteRT-LM 0.20.0) ENABLED")

android {
  namespace = "com.editerya"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.editerya"
    minSdk = 24
    targetSdk = 36
    versionCode = 16
    versionName = "2.4.11"

    buildConfigField("boolean", "CUSTOM_ARM64_SIMD_FFMPEG", useCustomSimdFfmpeg.toString())
    buildConfigField("boolean", "LIBPLACEBO_BUNDLED", customAarBundlesLibplacebo.toString())
    buildConfigField("boolean", "AI_SUBTITLE_NATIVE_BUNDLED", "true")
    buildConfigField(
      "String",
      "FFMPEG_ENGINE_VARIANT",
      when {
        customAarBundlesLibplacebo -> "\"FFmpegKit Next · ARM64-O3 · Libplacebo\""
        useCustomSimdFfmpeg -> "\"FFmpegKit Next · ARM64-O3\""
        else -> "\"FFmpegKit 8.1.9\""
      }
    )
    if (useCustomSimdFfmpeg) {
      ndk {
        abiFilters += listOf("arm64-v8a")
      }
    }

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  // Release and debug signing configurations used by local builds and CI workflows.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH")
        ?: providers.gradleProperty("EDITERYA_KEYSTORE_PATH").orNull
        ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
        ?: providers.gradleProperty("EDITERYA_STORE_PASSWORD").orNull
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
        ?: providers.gradleProperty("EDITERYA_KEY_PASSWORD").orNull
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  androidResources {
    noCompress.addAll(listOf("ttf", "otf"))
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      all { test ->
        test.maxHeapSize = "2g"
        val roboDir = file(
          System.getenv("ROBOLECTRIC_DEPENDENCY_DIR")
            ?: "${System.getProperty("user.home")}/.m2/repository/org/robolectric/android-all-instrumented/16-robolectric-13921718-i7"
        )
        val roboJar = roboDir.resolve("android-all-instrumented-16-robolectric-13921718-i7.jar")
        if (roboJar.isFile && roboJar.length() > 100_000_000L) {
          test.systemProperty("robolectric.offline", "true")
          test.systemProperty("robolectric.dependency.dir", roboDir.absolutePath)
        }
      }
    }
  }
  packaging {
    jniLibs {
      useLegacyPackaging = false
      // Both sherpa-onnx 2.0.3 (ORT 1.28.2) and onnxruntime-android 1.28.0 bundle ABI-identical
      // ORT API v28 libonnxruntime.so; pickFirst avoids duplicate native lib packaging error.
      pickFirsts += "**/libonnxruntime.so"
    }
  }
  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  if (useCustomSimdFfmpeg) {
    implementation(files(customFfmpegAarFile))
    if (!customAarBundlesSmartException) {
      implementation(libs.smart.exception.java)
    }
  } else {
    implementation(libs.ffmpeg.kit.full.gpl)
  }
  implementation(libs.androidx.media3.transformer)
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.effect)
  implementation(libs.androidx.media3.common)
  implementation(files(sherpaOnnxAarFile))
  implementation(libs.onnxruntime.android)
  implementation(libs.litertlm.android) {
    // We download/manage Hy-MT3-1.8B directly in private app storage and never use
    // Google Play AI Packs. Excluding ai-delivery prevents Play Core + WorkManagerInitializer +
    // Room WorkDatabase_Impl from being injected into app startup (which also avoids R8 stripping
    // reflective WorkDatabase_Impl.<init>() crashes before MainActivity.onCreate()).
    exclude(group = "com.google.android.play", module = "ai-delivery")
  }
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  testImplementation(platform(libs.androidx.compose.bom))
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
}
