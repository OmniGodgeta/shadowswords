# LibretroDroid's native code reads these classes and fields by name over JNI.
-keep class com.swordfish.libretrodroid.** { *; }
-keep class com.swordfish.radialgamepad.** { *; }
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
-dontwarn org.jni_zero.**
