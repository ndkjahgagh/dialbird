-optimizationpasses 5
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile

# Room Database, Entities, DAOs, and KSP generated *_Impl classes
-keep class * extends androidx.room.RoomDatabase
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class com.dialbird.app.data.db.** { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.dialbird.app.**$$serializer { *; }
-keepclassmembers class com.dialbird.app.data.config.** { *** Companion; }
-keepclassmembers class com.dialbird.app.sports.** { *** Companion; }
-keepclassmembers class com.dialbird.app.ui.** { *** Companion; }
-keepclasseswithmembers class com.dialbird.app.data.config.** { kotlinx.serialization.KSerializer serializer(...); }
-keepclasseswithmembers class com.dialbird.app.sports.** { kotlinx.serialization.KSerializer serializer(...); }
-keepclasseswithmembers class com.dialbird.app.ui.** { kotlinx.serialization.KSerializer serializer(...); }

# WorkManager Workers (instantiated via reflection)
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.work.InputMerger

# Media3 ExoPlayer & Jellyfin FFmpeg JNI / reflection entry points
-keep class androidx.media3.decoder.** { *; }
-keep class androidx.media3.exoplayer.audio.** { *; }
-dontwarn androidx.media3.**
-keep class org.jellyfin.media3.ffmpeg.** { *; }
-dontwarn org.jellyfin.media3.ffmpeg.**
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Gson JsonReader & OkHttp / Tink / Security Crypto
-keep class com.google.gson.stream.** { *; }
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# SMBJ pure-Java SMB2/SMB3 NAS client & BouncyCastle JCA providers
-keep class com.hierynomus.smbj.** { *; }
-keep class com.hierynomus.mssmb2.** { *; }
-keep class com.hierynomus.msdtyp.** { *; }
-keep class com.hierynomus.msdfsc.** { *; }
-keep class com.hierynomus.msfscc.** { *; }
-keep class com.hierynomus.ntlm.** { *; }
-keep class com.hierynomus.protocol.** { *; }
-keep class com.hierynomus.security.** { *; }
-keep class com.hierynomus.spnego.** { *; }
-keep class com.hierynomus.asn1.** { *; }
-keep class net.engio.mbassy.** { *; }
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-dontwarn com.hierynomus.**
-dontwarn net.engio.mbassy.**
-dontwarn javax.el.**
-dontwarn javax.security.auth.**
-dontwarn org.ietf.jgss.**
-dontwarn org.slf4j.**
