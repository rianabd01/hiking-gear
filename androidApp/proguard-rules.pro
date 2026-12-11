# Keep MapLibre JNI / reflection classes intact under R8
-keep class org.maplibre.android.** { *; }
-dontwarn org.maplibre.android.**
-keepclassmembers class * {
    @androidx.annotation.Keep <methods>;
    @androidx.annotation.Keep <fields>;
}
