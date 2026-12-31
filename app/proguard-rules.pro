# 类名和方法名一律保留：源码是公开的，改名省不了多少，却会让日志没法看，
# Rust 按名字回调 Kotlin、Root 进程按类名启动也都依赖原名。没有用到的代码照常删除。
-dontobfuscate
-keepattributes Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-dontwarn org.jetbrains.annotations.**
-dontwarn javax.naming.**

# Rust 按名字找的函数和回调对象
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
-keep interface dev.caraalink.**.*Callbacks { *; }
-keepclassmembers class * implements dev.caraalink.**.*Callbacks { *; }

# app_process 按类名启动的 Root / Shell 进程
-keepclasseswithmembers class dev.caraalink.**, io.github.hypercar.** { public static void main(java.lang.String[]); }

# protobuf-lite 通过反射读字段
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
