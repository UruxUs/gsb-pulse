# Keep Kotlinx Serialization models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.gsbpulse.android.data.**$$serializer { *; }
-keepclassmembers class com.gsbpulse.android.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.gsbpulse.android.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp, Jsoup & Tink compile-only annotations safety
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.jsoup.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
