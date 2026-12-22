# Home KTV Android TV R8 / ProGuard keep rules

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.homektv.tv.**$$serializer { *; }
-keepclassmembers class com.homektv.tv.** {
    *** Companion;
}
-keepclasseswithmembers class com.homektv.tv.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Media3 & bundled FFmpeg JNI decoder extension
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keepclassmembers class androidx.media3.decoder.ffmpeg.** { *; }
-keep class androidx.media3.exoplayer.** { *; }
-keepnames class * implements androidx.media3.common.Player$Listener { *; }
-dontwarn androidx.media3.**

# AndroidX ViewBinding & reflection-instantiated views/receivers
-keep class com.homektv.tv.databinding.** { *; }
-keep public class com.homektv.tv.BootReceiver
-keep public class com.homektv.tv.ui.MainActivity
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
