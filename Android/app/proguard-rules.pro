# =============================================================================
# Stacktrace & reflection/generics metadata
# =============================================================================
# Keep line numbers and obfuscate original filenames to "SourceFile" so release
# crashes remain retraceable with mapping.txt without leaking source file names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Preserve annotations, generic type signatures, and inner/enclosing class
# metadata required by Jackson and Kotlin/Compose runtime metadata.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# =============================================================================
# Application code (io.github.leaandroo.downloadany)
# =============================================================================
# Do NOT add a blanket -keep for io.github.leaandroo.downloadany.** — R8 should
# shrink and optimize app code and strip unused material-icons-extended glyphs.
# - Manifest components (DownloadAnyApplication, MainActivity,
#   DownloadForegroundService, StickerContentProvider, FileProvider) are kept
#   automatically by AAPT2-generated rules.
# - AndroidViewModel constructors (DownloadViewModel), Compose, and Coroutines
#   are kept via their AAR consumer ProGuard rules.
# - Enum values()/valueOf(String) (used by ConfigStore), Parcelable CREATORs,
#   native JNI methods, and @androidx.annotation.Keep are kept by
#   proguard-android-optimize.txt.
# - All app JSON persistence (AppUpdater, StickerPackStore, DownloadHistoryStore)
#   uses org.json.JSONObject/JSONArray or manual parsing (no reflection).

# =============================================================================
# youtubedl-android (library:0.18.1, ffmpeg:0.18.1, and transitive common)
# =============================================================================
# Keep library entry points, runtime helpers, and Jackson-mapped VideoInfo
# models (com.yausername.youtubedl_android.mapper.**).
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
-keep class com.yausername.common.** { *; }

# =============================================================================
# Jackson (transitive dependency of youtubedl-android:library)
# =============================================================================
# Preserve Jackson annotations, annotated model members, TypeReference subtypes,
# and serializer/deserializer constructors under R8 full mode.
-keep class com.fasterxml.jackson.annotation.** { *; }
-keepclassmembers class * {
    @com.fasterxml.jackson.annotation.* <fields>;
    @com.fasterxml.jackson.annotation.* <methods>;
}
-keep class com.fasterxml.jackson.core.type.TypeReference { *; }
-keep class * extends com.fasterxml.jackson.core.type.TypeReference { *; }
-keepnames class com.fasterxml.jackson.** { *; }
-keepclassmembers class * extends com.fasterxml.jackson.databind.JsonSerializer {
    public <init>(...);
}
-keepclassmembers class * extends com.fasterxml.jackson.databind.JsonDeserializer {
    public <init>(...);
}

# Jackson optionally references desktop-only JDK APIs absent from Android.
-dontwarn java.beans.**
-dontwarn javax.xml.**
-dontwarn org.w3c.dom.bootstrap.DOMImplementationRegistry

# =============================================================================
# Apache Commons Compress (transitive dependency of youtubedl-android:common)
# =============================================================================
# ExtraFieldUtils instantiates ZipExtraField implementations reflectively when
# extracting bundled Python/FFmpeg archives on startup.
-keep class * implements org.apache.commons.compress.archivers.zip.ZipExtraField {
    public <init>();
}

# Optional compression codecs referenced by commons-compress but not bundled.
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.apache.commons.codec.**
