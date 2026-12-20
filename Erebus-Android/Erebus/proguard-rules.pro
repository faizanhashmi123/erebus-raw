# Preserve line numbers for crash stack traces
-keepattributes LineNumberTable,SourceFile,*Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep all JNI native methods and their owning classes
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep classes & callbacks looked up via JNI FindClass / GetMethodID / GetFieldID
-keep class com.erebus.raw.camera.NativeCamera { *; }
-keep class com.erebus.raw.camera.NativeCamera$* { *; }
-keep class com.erebus.raw.camera.NativeCameraBuffer { *; }
-keep class com.erebus.raw.camera.NativeCameraInfo { *; }
-keep class com.erebus.raw.camera.NativeCameraMetadata { *; }
-keep class com.erebus.raw.camera.NativeCameraSessionBridge { *; }
-keep class com.erebus.raw.camera.NativeCameraManager { *; }
-keep class com.erebus.raw.camera.NativeCameraSessionListener { *; }
-keep class com.erebus.raw.camera.VideoRecordingStats { *; }
-keep class com.erebus.raw.processor.ContainerMetadata { *; }
-keep class com.erebus.raw.processor.NativeProcessor { *; }
-keep class com.erebus.raw.processor.NativeProcessor$* { *; }
-keep class com.erebus.raw.processor.PostProcessWorker { *; }

# Keep Camera2 callbacks in case OEM frameworks invoke/inspect them
-keep class * extends android.hardware.camera2.CameraDevice$StateCallback { *; }
-keep class * extends android.hardware.camera2.CameraCaptureSession$StateCallback { *; }
-keep class * extends android.hardware.camera2.CameraCaptureSession$CaptureCallback { *; }

# Keep Kotlin enums (values / valueOf used for prefs & reflection)
-keepclassmembers enum com.erebus.raw.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep Moshi / reflection-serialized data models
-keep class com.squareup.moshi.** { *; }
-keep @com.squareup.moshi.JsonClass class * { *; }
-keepclassmembers class * {
    @com.squareup.moshi.Json <fields>;
}

# Keep WorkManager workers
-keep class * extends androidx.work.Worker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Suppress harmless warnings for optional transitive refs
-dontwarn org.apache.commons.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**
