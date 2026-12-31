-dontwarn io.github.libxposed.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-keep class com.akinachan.mipayhce.xposed.** { *; }
-keep class com.akinachan.mipayhce.kit.** { *; }
-keep class com.akinachan.mipayhce.xposed.common.kit.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class io.github.libxposed.service.** { *; }

# DexKit JNI bindings and FlatBuffers bridge classes
-keep class org.luckypray.dexkit.** { *; }
-keepclasseswithmembers,includedescriptorclasses class org.luckypray.dexkit.** {
    native <methods>;
}
-keep class com.google.flatbuffers.** { *; }
-dontwarn org.luckypray.dexkit.**
