# 保留 Shizuku UserService 及 AIDL 接口，防止混淆导致反射实例化失败
-keep class com.bunnytouch.fx.shizuku.** { *; }
-keep interface com.bunnytouch.fx.shizuku.** { *; }
-keep class rikka.shizuku.** { *; }
