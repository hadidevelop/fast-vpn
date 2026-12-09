# R8 rules for Fast VPN (release). The app's own code is shrunk and
# optimized; what is reached by name from outside the Kotlin code is kept.

# Readable stack traces in crash reports (About shows the core's; the app's
# own come from Android). The mapping file of each release is kept by CI.
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile

# The WebView bridge (Firefox account sign-in page): its methods are called
# by name from JavaScript.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Components named in the manifest (activity, VPN and tile services,
# receivers, the Application) are kept by AAPT's rules; their classes are
# also reached by Android through reflection-like lookups by name, so keep
# their names explicitly too.
-keep class * extends android.app.Service
-keep class * extends android.content.BroadcastReceiver
-keep class * extends android.app.Application
-keep class com.fastvpn.app.MainActivity

# WorkManager creates workers by class name (stored in its database across
# app updates): a renamed worker would fail to start after an update.
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Enums whose names are saved in the settings (enumValueOf / name).
-keepclassmembers enum com.fastvpn.app.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# The Go core runs as its own program (libfastcore.so), not through JNI, so
# nothing in the app is called from native code today. If a gomobile AAR
# (packages go.*, Seq) or another JNI library is put in libs/, its classes
# are looked up from native code by name and must stay as they are.
-keep class go.** { *; }
-keep class mobile.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Xray and Tor are separate programs too (libxray.so, libtor.so started by
# the core; Psiphon is inside the core): no Java classes to keep for them.

# org.json is part of Android; nothing of it is in the APK.
-dontwarn org.json.**
