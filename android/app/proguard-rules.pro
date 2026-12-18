-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile

# Room Database, Entities, DAOs, and KSP generated *_Impl classes
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class com.dialbird.app.**.*_Impl { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }

# Kotlinx Serialization
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.dialbird.app.**$$serializer { *; }
-keep class * implements kotlinx.serialization.internal.GeneratedSerializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class com.dialbird.app.** { *** Companion; }
-if @kotlinx.serialization.Serializable class com.dialbird.app.**
-keepclassmembers class <1>$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}

# WorkManager Workers (instantiated via reflection)
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.work.InputMerger

# Google Cast SDK OptionsProvider (instantiated via reflection on handheld devices only)
-keep class com.dialbird.app.cast.DialbirdCastOptionsProvider { *; }
-keep class * implements com.google.android.gms.cast.framework.OptionsProvider { *; }

# Media3 ExoPlayer & in-tree Apache-2.0 Media3 FFmpeg JNI / reflection entry points.
# media3-exoplayer ships consumer rules for the reflective extension-renderer constructors
# (FfmpegAudioRenderer etc.), and our in-tree FfmpegAudioDecoder (linked dynamically against
# LGPL-3.0 FFmpeg 9.0.1 shared libraries from libmpv-android-lgpl) uses JNI callback
# FfmpegAudioDecoder.growOutputBuffer. The app also references FfmpegLibrary reflectively/directly
# and the JNI library binds Java_androidx_media3_decoder_ffmpeg_* symbols, so that package is kept.
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep,includedescriptorclasses class androidx.media3.decoder.SimpleDecoderOutputBuffer { *; }
-dontwarn androidx.media3.**
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# LGPL libmpv (dev.jdtech.mpv.MPVLib) JNI, inner classes & native callbacks
-keep class dev.jdtech.mpv.MPVLib { *; }
-keep class dev.jdtech.mpv.MPVLib$* { *; }
-dontwarn dev.jdtech.mpv.**

# ExoplayerHdrUtils / libdovi Rust JNI bridge (Dolby Vision Profile 7 -> 8.1)
-keep class com.suyashbelekar.exoplayerhdrutils.** { *; }
-dontwarn com.suyashbelekar.exoplayerhdrutils.**

# libass-android (ass-media + ass-kt) JNI & native subtitle renderer
-keep class io.github.peerless2012.ass.** { *; }
-dontwarn io.github.peerless2012.ass.**

# OkHttp / Tink / Security Crypto
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepnames class com.google.crypto.tink.shaded.protobuf.InvalidProtocolBufferException

# SMBJ pure-Java SMB2/SMB3 NAS client.
# smbj 0.13.0 + asn-one were audited for reflection; the only reflective entry points are:
#  - SmbConfig.getDefaultAuthenticators(): Class.forName("...SpnegoAuthenticator$Factory").newInstance()
#    (taken only on non-Android JVMs; kept so the lookup cannot break if detection changes);
#  - EnumWithValue.EnumUtils: Class.getEnumConstants() on SMB flag/status enums (needs values());
#  - SMBEventBus (MBassador): @net.engio.mbassy.listener.Handler methods discovered reflectively.
# SMBJ's default BCSecurityProvider calls the BouncyCastle lightweight API directly (no JCA
# provider lookup by class-name strings), so BouncyCastle needs no keep rules.
-keep class com.hierynomus.smbj.auth.SpnegoAuthenticator$Factory { <init>(); }
-keepclassmembers enum com.hierynomus.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers class com.hierynomus.** {
    @net.engio.mbassy.listener.Handler <methods>;
}
# MBassador builds handler invocations, filters and subscriptions via reflection throughout;
# it is a small library, so it is kept whole rather than enumerating its internals.
-keep class net.engio.mbassy.** { *; }
-dontwarn com.hierynomus.**
-dontwarn net.engio.mbassy.**
-dontwarn javax.el.**
-dontwarn javax.security.auth.**
-dontwarn org.ietf.jgss.**
-dontwarn org.slf4j.**

# C03 defense-in-depth: prevent R8 from mis-inlining StreamFieldCipher.Companion.newKey() into large suspend state machines.
-keepclassmembers class com.dialbird.app.data.config.StreamFieldCipher$Companion {
    java.lang.String newKey();
}
