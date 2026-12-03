# Keep JNI entry points if R8/ProGuard is enabled
-keepclasseswithmembernames class com.cloudrdp.nativeengine.** {
    native <methods>;
}
