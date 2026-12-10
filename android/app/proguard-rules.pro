# Keep all @Keep annotated DTOs and Firebase models
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Keep Gson generic type signatures
-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses

# Keep Android Auto CarAppService & Session classes
-keep class com.garagedoor.v2.car.** { *; }
-keep class * extends androidx.car.app.CarAppService { *; }
-keep class * extends androidx.car.app.Session { *; }

# Keep OkHttp / Kotlin coroutines internals safely
-dontwarn okhttp3.**
-dontwarn okio.**
