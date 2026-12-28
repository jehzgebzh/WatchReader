# Keep Room entities, DAOs, ViewModels, Gson models, and NanoHTTPD DTOs intact under R8 full mode
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes *Annotation*

-keep class com.watchreader.data.db.** { *; }
-keep class com.watchreader.engine.source.** { *; }
-keep class com.watchreader.engine.web.** { *; }
-keep class com.watchreader.engine.device.** { *; }
-keep class com.watchreader.server.** { *; }
-keep class * extends androidx.lifecycle.ViewModel { *; }
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
-keep class com.google.gson.** { *; }

-dontwarn org.jsoup.**
-dontwarn fi.iki.elonen.**
-dontwarn com.google.zxing.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.mozilla.javascript.**
-dontwarn org.mozilla.classfile.**

# Keep Rhino interpreter core and sandboxed Legado JS bridge methods under R8
-keep class com.watchreader.engine.source.LegadoJsBridge { public *; }
-keep class com.watchreader.engine.source.LegadoSourceJsBinding { public *; }
-keep class com.watchreader.engine.source.LegadoCookieJsBinding { public *; }
-keep class org.mozilla.javascript.Context { *; }
-keep class org.mozilla.javascript.ContextFactory { *; }
-keep class org.mozilla.javascript.ClassShutter { *; }
-keep class org.mozilla.javascript.ScriptableObject { *; }
-keep class org.mozilla.javascript.NativeJSON { *; }
-keep class org.mozilla.javascript.regexp.** { *; }
