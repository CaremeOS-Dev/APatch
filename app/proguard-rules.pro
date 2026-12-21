# JNI: libapjni.so binds these methods by exact name in JNI_OnLoad. If R8 strips or
# renames one (it follows only *referenced* code -- suPromptPoll became dead code
# once the app stopped polling), RegisterNatives fails, JNI_OnLoad returns 0 and the
# whole app dies with UnsatisfiedLinkError before onCreate finishes.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.zcg.apatch.Natives { *; }
-keep class com.zcg.apatch.Natives$SuRequest { *; }
-keep class com.zcg.apatch.Natives$Profile { *; }
-keep class com.zcg.apatch.Natives$KPMCtlRes { *; }

# HiddenApiBypass reaches framework members through Unsafe + MethodHandles on classes it
# looks up by name; -repackageclasses / -allowaccessmodification must not touch it.
-keep class org.lsposed.hiddenapibypass.** { *; }

-dontwarn org.bouncycastle.jsse.BCSSLParameters
-dontwarn org.bouncycastle.jsse.BCSSLSocket
-dontwarn org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
-dontwarn org.conscrypt.Conscrypt$Version
-dontwarn org.conscrypt.Conscrypt
-dontwarn org.conscrypt.ConscryptHostnameVerifier
-dontwarn org.openjsse.javax.net.ssl.SSLParameters
-dontwarn org.openjsse.javax.net.ssl.SSLSocket
-dontwarn org.openjsse.net.ssl.OpenJSSE
-dontwarn java.beans.Introspector
-dontwarn java.beans.VetoableChangeListener
-dontwarn java.beans.VetoableChangeSupport
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.PropertyDescriptor

# Module ZIP handling supports XZ; Commons Compress also references optional Zstandard.
-dontwarn com.github.luben.zstd.ZstdInputStream

# Keep ini4j Service Provider Interface
-keep,allowobfuscation,allowoptimization class org.ini4j.spi.** { *; }

# Kotlin
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void check*(...);
    public static void throw*(...);
}

# Keep JNI methods registered dynamically via JNI_OnLoad even when unreferenced
-keep class com.zcg.apatch.Natives {
    native <methods>;
}
-keep class com.zcg.apatch.magica.AppZygotePreload {
    native <methods>;
}

-repackageclasses
-allowaccessmodification
-overloadaggressively
-renamesourcefileattribute SourceFile

# APatchCli.refresh() resets libsu's MainShell singleton fields via reflection.
-keepclassmembers class com.topjohnwu.superuser.internal.MainShell {
    private static com.topjohnwu.superuser.internal.ShellImpl[] mainShell;
    private static boolean isInitMain;
    private static com.topjohnwu.superuser.internal.BuilderImpl mainBuilder;
}
