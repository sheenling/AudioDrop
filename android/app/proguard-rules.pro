# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

-dontobfuscate

# `adb shell am instrument` loads these classes by name from the manifest, and the injection
# reflect the framework only — R8 cannot see any reference to them, so keep the whole package.
-keep class io.github.mkckr0.audio_share_app.inject.** { *; }

-keep class io.github.mkckr0.audio_share_app.pb.** { *; }
-keep class io.github.mkckr0.audio_share_app.relay.pb.** { *; }

# kadb resolves its pairing transport, SPAKE2 and hidden Conscrypt bridge reflectively by name.
-keep class com.flyfishxu.kadb.** { *; }
-keep class org.conscrypt.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-keep class com.github.flyfish233.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn com.flyfishxu.kadb.**
-dontwarn org.conscrypt.**
-dontwarn org.lsposed.hiddenapibypass.**
-dontwarn org.bouncycastle.**

# The Shizuku route calls `Shizuku.newProcess` and `KadbCert`'s static fields by reflection.
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# Conscrypt ships adapters for the platform TLS stack of old Android releases
# (com.android.org.conscrypt / org.apache.harmony.xnet.provider.jsse). Those classes only exist
# inside the OS itself, never on the app classpath, so R8 sees them as missing. They are never
# reached on a device: the bundled provider is what kadb uses for the pairing handshake.
-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl

-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
}
