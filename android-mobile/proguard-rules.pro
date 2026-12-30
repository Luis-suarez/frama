# Keep UniFFI, JNA, Media3 FFmpeg audio extension, OkHttpDataSource, libass, Coil3, CameraX & ZXing intact under R8.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.** { *; }
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class androidx.media3.exoplayer.DefaultRenderersFactory { *; }
-keep class androidx.media3.datasource.okhttp.** { *; }
-keep class androidx.media3.session.** { *; }
# AssMatroskaExtractor reflects private fields on MatroskaExtractor for MKV embedded fonts/ASS samples.
-keepclassmembers class androidx.media3.extractor.mkv.MatroskaExtractor {
    androidx.media3.extractor.ExtractorOutput extractorOutput;
    androidx.media3.common.util.ParsableByteArray subtitleSample;
}
-keep class io.github.peerless2012.ass.** { *; }
-keep class androidx.core.content.FileProvider { *; }
-keep class coil3.** { *; }
-keep class androidx.camera.** { *; }
-keep class com.google.zxing.** { *; }

# Keep Kotlin reflection/metadata referenced by JNA Structure field ordering.
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations
-keepclassmembers class * extends com.sun.jna.Structure {
    public <fields>;
}

-dontwarn java.awt.**
-dontwarn javax.naming.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
