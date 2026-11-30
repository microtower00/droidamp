# DroidAmp Release R8 Rules (Offline Audio Player + Media3 + Compose)
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod
-renamesourcefileattribute DroidAmp

# Keep application entrypoints and process-bound services cleanly
-keep class com.droidamp.player.MainActivity { *; }
-keep class com.droidamp.player.audio.service.DroidAmpPlaybackService { *; }
-keep class com.droidamp.player.DroidAmpAppContainer { *; }
-keep class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}

# Media3 / ExoPlayer runtime reflection and Service hooks
-dontwarn androidx.media3.**
-keep class androidx.media3.exoplayer.** { *; }
-keep class androidx.media3.session.** { *; }
-keep class androidx.media3.extractor.** { *; }

# Coroutines & Kotlin
-dontwarn kotlinx.coroutines.**
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# DataStore Preferences
-keepclassmembers class * extends androidx.datastore.preferences.protobuf.GeneratedMessageLite {
    <fields>;
}
