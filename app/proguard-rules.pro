# Add project specific ProGuard rules here.
-keepattributes *Annotation*

# SlothSpeak API models
-keep class com.slothspeak.api.models.** { *; }

# Moshi
-keep class com.squareup.moshi.** { *; }
-keepclassmembers class * {
    @com.squareup.moshi.Json <fields>;
}
-keepclassmembers @com.squareup.moshi.JsonClass class * extends java.lang.Enum {
    <fields>;
    **[] values();
}
-keep class **JsonAdapter {
    <init>(...);
    <fields>;
}
-keepnames @com.squareup.moshi.JsonClass class *

# Retrofit
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-keepattributes AnnotationDefault
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
# Keep interfaces that have Retrofit HTTP-annotated methods (preserves generic signatures)
-if interface * { @retrofit2.http.* <methods>; }
-keep,allowobfuscation,allowshrinking interface <1>
# Retrofit reflects on these types at runtime for suspend function support
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn javax.annotation.**
-dontwarn kotlin.Unit
-dontwarn retrofit2.KotlinExtensions
-dontwarn retrofit2.KotlinExtensions$*

# OkHttp
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Room
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-keepclassmembers @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao class *

# Kotlin coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# Kotlin serialization (keep metadata for reflection)
-keepattributes RuntimeVisibleAnnotations
-keep class kotlin.Metadata { *; }

# ONNX Runtime (used by Silero VAD)
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Silero VAD
-keep class com.konovalov.vad.** { *; }

# sherpa-onnx (on-device streaming STT + Piper TTS) — JNI resolves
# classes/methods by name
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.slothspeak.audio.SherpaStopCallback {
    public java.lang.Integer invoke(float[]);
}
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn com.k2fsa.sherpa.onnx.**

# piper-phonemize — the text frontend sherpa-onnx >= 2.0 needs for Piper VITS
# voices. JNI resolves the Kotlin wrappers by name.
-keep class com.github.csukuangfj.piper.phonemize.** { *; }
-dontwarn com.github.csukuangfj.piper.phonemize.**

# Commons Compress (tar.bz2 voice archives). Only the bzip2/tar readers are
# used; the optional codecs it references are not packaged.
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.ow2.asm.**
