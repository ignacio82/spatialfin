# Keep QuickJS JNI entrypoints and callback classes under R8 full mode.
-keep class com.dokar.quickjs.** { *; }
-keepclassmembers class com.dokar.quickjs.** { *; }
