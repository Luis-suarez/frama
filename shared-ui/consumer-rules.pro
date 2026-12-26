# Preserve JNA, UniFFI, and Media3 FFmpeg reflection-loaded symbols under R8/ProGuard.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.** { *; }
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-dontwarn java.awt.**
