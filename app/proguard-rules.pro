# JNI: el código nativo busca estos métodos por nombre.
-keep class com.nemochat.app.llm.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
