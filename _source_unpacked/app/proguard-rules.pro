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
# Junrar uses archive model types across the extraction API; keep these classes intact.
-keep class com.github.junrar.** { *; }
-dontwarn org.slf4j.**
# Shizuku API (including reflective newProcess access for Android/data & obb browsing).
-keep class rikka.shizuku.** { *; }

# Zip4jArchiveReader uses the pinned Zip4j 2.11.5 ZipModel to open a split-aware
# ZipInputStream with a runtime-sized Zip4jConfig; keep this reflective field stable.
-keepclassmembers class net.lingala.zip4j.ZipFile {
    private net.lingala.zip4j.model.ZipModel zipModel;
}

# JNI symbols and callback method names are resolved by exact native names.
-keep class com.example.videostego.archive.NativeSevenZipBridge { *; }
-keep interface com.example.videostego.archive.NativeSevenZipCancel { *; }
-keep interface com.example.videostego.archive.NativeSevenZipOutput { *; }
