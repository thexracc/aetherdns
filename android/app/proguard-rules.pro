# Keep the frozen 7-function JNI bridge and 3-callback interface intact.
-keep class app.aetherdns.native.NativeBridge {
    native <methods>;
}
-keep interface app.aetherdns.native.NativeCallbacks { *; }
-keep class * implements app.aetherdns.native.NativeCallbacks { *; }
-keepattributes *Annotation*, InnerClasses, Signature

# Keep Kotlin serializers in the pure-JVM core contract module.
-keepclassmembers class app.aetherdns.core.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class app.aetherdns.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}
