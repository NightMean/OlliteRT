# ============================================================================
# OlliteRT ProGuard / R8 Rules
# ============================================================================

# Open-source project — keep class/method names readable in stack traces and APK.
# R8 still removes unused code (tree-shaking) and optimizes, just skips renaming.
-dontobfuscate

# The diagnostic log keeps the text of the errors of this app, but not of a library, which can quote a
# prompt. It uses the class name, so R8 must not merge an error of a library into one of these classes.
-keep,allowshrinking class com.ollitert.llm.server.** extends java.lang.Throwable

# --- kotlinx.serialization ---
# Keep serialization-related metadata and generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.ollitert.llm.server.**$$serializer { *; }
-keepclassmembers class com.ollitert.llm.server.** {
    *** Companion;
}
-keepclasseswithmembers class com.ollitert.llm.server.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# --- Kotlin Reflect ---
# Used for runtime type inspection
-keep class kotlin.reflect.** { *; }
-keep class kotlin.Metadata { *; }

# --- Ktor CIO ---
# Ktor references java.lang.management classes not present on Android
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean

# --- Protobuf Lite ---
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }

# --- Hilt / Dagger ---
# Hilt generates components at compile time; R8 handles most of it,
# but keep the entry points
-keep class dagger.hilt.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper { *; }

# --- LiteRT LM ---
# Keep the LiteRT LM SDK classes (native bridge)
-keep class com.google.ai.edge.litertlm.** { *; }

# --- MediaPipe speech ---
# The native library creates these classes and calls their members by name
-keep class com.google.mediapipe.tasks.audio.** { *; }
# Left out in build.gradle.kts
-dontwarn com.google.android.datatransport.**
# Annotations that the library needs only when it is compiled
-dontwarn com.google.auto.value.**

# --- Compose ---
# Compose compiler handles most optimizations; keep runtime stability annotations
-dontwarn androidx.compose.**

# --- General Android ---
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep BuildConfig fields accessible at runtime
-keep class com.ollitert.llm.server.BuildConfig { *; }

# --- Release Log Stripping ---
# Remove debug and verbose log calls from release builds.
# R8 treats these as no-ops and eliminates the call sites entirely,
# including string concatenation for the message argument.
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}
-assumenosideeffects class com.ollitert.llm.server.diagnostics.Log {
    public int d(...);
    public static int d$default(...);
}
