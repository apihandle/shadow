# Shadow release shrinking rules.
# Native, serialization, speech-recognition and system-service entry points
# are reached reflectively or from native code, so their names must survive.

# General attributes required by Kotlin, serialization and JNA reflection.
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-keepattributes AnnotationDefault
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# Application, activity and system-bound services named in the manifest.
-keep class com.shadow.agent.ShadowApplication { *; }
-keep class com.shadow.agent.MainActivity { *; }
-keep class com.shadow.agent.accessibility.ShadowAccessibilityService { *; }
-keep class com.shadow.agent.voice.ShadowVoiceService { *; }
-keep class com.shadow.agent.voice.ShadowQuickTileService { *; }

# llama.cpp JNI bridge: native methods, callbacks and loaded model handles.
-keep class com.shadow.agent.llm.LlamaBridge { *; }
-keepclassmembers class com.shadow.agent.llm.LlamaBridge {
    native <methods>;
    *** onToken(...);
    *** onComplete(...);
    *** onError(...);
}
-keep class com.shadow.agent.llm.** { *; }

# kotlinx.serialization: keep serializers and the generated companion accessors.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keep,includedescriptorclasses class com.shadow.agent.**$$serializer { *; }
-keepclassmembers class com.shadow.agent.** {
    *** Companion;
}
-keepclasseswithmembers class com.shadow.agent.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.shadow.agent.**$* {
    *** $$serializer;
}

# Vosk offline speech recognition and its JNA native bridge.
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Structure { *; }
-keepclassmembers class * extends com.sun.jna.Structure {
    <fields>;
}
-dontwarn com.sun.jna.**
-dontwarn org.vosk.**

# OkHttp and Okio platform probes.
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# DataStore and coroutines service-loader entry points.
-keep class androidx.datastore.** { *; }
-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**
