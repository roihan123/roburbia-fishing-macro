# Keep Shizuku UserService & AIDL interfaces intact under R8 minification
-keep class com.roihan123.roburbiamacro.shizuku.** { *; }
-keep class com.roihan123.roburbiamacro.io.ShizukuInputService { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn android.hardware.input.InputManagerGlobal
-dontwarn rikka.shizuku.**
