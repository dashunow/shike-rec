# ShiKe Native Audio JNI Engine (libshike_audio.so)
-keep class com.shike.rec.NativeAudioEngine {
    native <methods>;
}

# DeepFilterNet offline neural noise suppression (libdf.so JNI & Kotlin wrapper)
-keep class com.kaleyra.noise_filter.** { *; }
-keep class com.rikorose.deepfilternet.** { *; }
