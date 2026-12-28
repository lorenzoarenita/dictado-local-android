# R8 Full Mode — zero-bloat rules

# Mantener componentes Android declarados en AndroidManifest.xml
-keep public class dev.dictadolocal.android.service.** { *; }
-keep public class dev.dictadolocal.android.ui.** { *; }

# Sherpa-ONNX JNI bindings (no ofuscar clases ni métodos nativos)
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
-dontwarn org.apache.commons.compress.**

# Eliminar llamadas a Log.d / Log.v en builds de release
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
