# 只删掉没用到的图标（CarPlay 模块引用了整套图标库），其它代码原样保留、不改名：
# Root 进程按类名启动、Rust 按名字回调、protobuf 用反射，都经不起改名。
-dontobfuscate
-dontoptimize
-keep class !androidx.compose.material.icons.**,** { *; }
-dontwarn **
