# Shadow release shrinking rules (v1.1.0 Gemini Live, no native code).

-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-keepattributes AnnotationDefault
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# Application, activity and system-bound services named in the manifest.
-keep class com.shadow.agent.ShadowApplication { *; }
-keep class com.shadow.agent.MainActivity { *; }
-keep class com.shadow.agent.accessibility.ShadowAccessibilityService { *; }
-keep class com.shadow.agent.tile.ShadowQuickTileService { *; }

# kotlinx.serialization: keep serializers and companion accessors.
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

# OkHttp and Okio platform probes.
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# EncryptedSharedPreferences / Tink.
-keep class androidx.security.crypto.** { *; }
-dontwarn com.google.crypto.tink.**

# DataStore and coroutines service-loader entry points.
-keep class androidx.datastore.** { *; }
-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**
