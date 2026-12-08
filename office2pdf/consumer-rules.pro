# office2pdf consumer ProGuard/R8 rules.
#
# Everything below is reachable only through reflection, JNI or AIDL, so R8
# cannot infer it from the application code.

# --- Public SDK surface -----------------------------------------------------
-keep public class com.office2pdf.api.** { public *; }
-keep public interface com.office2pdf.api.** { *; }
-keep public class com.office2pdf.probe.** { public *; }

# Typed exceptions must keep their names and messages for callers that log them.
-keepnames class com.office2pdf.api.** extends java.lang.Exception
-keepclassmembers class com.office2pdf.api.** extends java.lang.Exception {
    <init>(...);
}
-keepattributes Exceptions,Signature,InnerClasses,EnclosingMethod,*Annotation*,KotlinMetadata

# Kotlin default-argument and @JvmOverloads synthetic bridges.
-keepclassmembers class com.office2pdf.api.** {
    synthetic <methods>;
    *** Companion;
}
-keepclasseswithmembers class com.office2pdf.api.** {
    kotlin.Metadata <fields>;
}

# --- JNI --------------------------------------------------------------------
# Native methods and the class that declares them (the bridge resolves the
# class/method names from C++).
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.office2pdf.nativebridge.** { *; }
-keep interface com.office2pdf.nativebridge.** { *; }

# --- AIDL / isolated worker ------------------------------------------------
-keep class com.office2pdf.isolated.** { *; }
-keep interface com.office2pdf.isolated.** { *; }
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keep class com.office2pdf.isolated.ConversionWorkerService { *; }

# --- Value types ------------------------------------------------------------
# ConversionResult/EngineStatus are already kept by the public API rule above.
