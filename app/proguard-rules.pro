# The WebRTC AAR ships without consumer rules. Its native library looks up
# these callbacks, their declaring classes and their parameter types by name.
-keepclasseswithmembers,includedescriptorclasses class org.webrtc.** {
    @org.webrtc.CalledByNative *;
}
-keepclasseswithmembers,includedescriptorclasses class org.jni_zero.** {
    @org.jni_zero.CalledByNative *;
}

# Vosk binds its native methods through JNA by name.
-keep class org.vosk.LibVosk { *; }
-keep class com.sun.jna.** { *; }

# QVAC's worker and Bare Kit are reached by name from native code and AIDL.
-keep class to.holepunch.bare.kit.** { *; }
-keep class io.tether.qvac.sdk.barekit.** { *; }

# JNA (via Vosk) has desktop AWT helpers that never run on Android.
-dontwarn java.awt.**
