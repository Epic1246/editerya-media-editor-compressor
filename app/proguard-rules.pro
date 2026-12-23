# Editerya — R8 / ProGuard Rules

# Keep FFmpegKit & SmartException JNI classes and native callbacks
-keep class com.arthenica.ffmpegkit.** { *; }
-keep class com.arthenica.smartexception.** { *; }
-dontwarn com.arthenica.ffmpegkit.**
-dontwarn com.arthenica.smartexception.**

# Keep custom JNI bridges matching exact C symbols in app/src/main/cpp/
-keep class com.editerya.service.NativeCpuAffinity {
    *;
}
-keep class com.editerya.data.NativeTurboYuv {
    *;
}


# Keep Sherpa-ONNX (Parakeet Ultra / Qwen3-ASR / Silero VAD) & ONNX Runtime (Balbal-v2-Manas / Smart-Turn v3) JNI classes
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Keep Google LiteRT-LM & LiteRT GPU (OpenCL / ML Drift) JNI bridges, callbacks, and JSON models
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class !com.google.ai.edge.litert.deployment.**,com.google.ai.edge.litert.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
-dontwarn com.google.ai.edge.litert.**
-dontwarn com.google.android.play.**
-dontwarn com.google.android.gms.**

# Keep AndroidX Startup initializers & Room database constructors so R8 never strips reflective <init>()
-keep class * implements androidx.startup.Initializer {
    <init>();
}
-keep class * extends androidx.room.RoomDatabase {
    <init>();
}

# Keep Media3 & Throwable class names and runtime annotations readable for Compose locals, compatibility checks, and crash reports
-keepattributes SourceFile,LineNumberTable,RuntimeVisibleAnnotations,AnnotationDefault
-keepnames class * extends java.lang.Throwable
-keep class androidx.media3.exoplayer.** { *; }
-keep class androidx.media3.extractor.** { *; }
-keep class androidx.media3.datasource.** { *; }
-keep class androidx.media3.container.** { *; }
-keep class androidx.media3.decoder.** { *; }
-keep class androidx.media3.effect.** { *; }
-keep class androidx.media3.common.** { *; }
-dontwarn androidx.media3.**

