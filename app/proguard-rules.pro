-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# Preserve InnerTubeX & QuackJS classes and serialization models
-keep class com.metrolist.innertubex.** { *; }
-keep class com.metrolist.quackjs.** { *; }

# Keep BotGuard WebView @JavascriptInterface callbacks
-keepclassmembers class com.sonicpulse.music.data.potoken.BotGuardPoTokenMinter {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep AppWidgetProvider & Palette
-keep class com.sonicpulse.music.widget.SonicPulseWidgetProvider { *; }
-keep class androidx.palette.graphics.** { *; }

# kotlinx.serialization
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.sonicpulse.music.**$$serializer { *; }
-keepclassmembers class com.sonicpulse.music.** {
    *** Companion;
}
-keepclasseswithmembers class com.sonicpulse.music.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Ktor & OkHttp
-dontwarn java.lang.management.**
-dontwarn kotlin.reflect.full.**
-dontwarn kotlin.reflect.jvm.**
-dontwarn io.ktor.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.**
