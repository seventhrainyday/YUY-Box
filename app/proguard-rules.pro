# YUY-Box R8 规则
# libbox（gomobile/Java）通过 JNI 反射和导出符号访问，不能被裁剪或改名。
-keep class io.nekohasekai.libbox.** { *; }
-keep class go.** { *; }
-keep class com.yuybox.app.engine.mihomo.MihomoNative { *; }
-keep class com.yuybox.app.engine.xray.XrayNative { *; }
-keepclasseswithmembernames class com.yuybox.app.engine.** {
    native <methods>;
}
-keep class com.yuybox.app.service.** { *; }
-keep class com.yuybox.app.system.** { *; }
-keep class com.yuybox.app.data.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,SourceFile,LineNumberTable
-dontwarn io.nekohasekai.libbox.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn sun.misc.**

# kotlinx.serialization
-keepclassmembers class **$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.yuybox.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

# OkHttp / zxing
-dontwarn org.bouncycastle.crypto.**
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
