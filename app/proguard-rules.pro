-dontwarn io.github.libxposed.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-keep class com.akinachan.mipayhce.xposed.** { *; }
-keep class io.github.libxposed.service.** { *; }
