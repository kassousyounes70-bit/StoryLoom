# StoryLoom R8 / ProGuard Obfuscation Rules
-repackageclasses 'a'
-allowaccessmodification
-optimizationpasses 5
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SL

# Keep JSON model classes used for styles_manifest.json parsing
-keep class com.storyloom.studio.StylePack { *; }
-keep class com.storyloom.studio.StylesManifest { *; }

# Strip debug logs in release builds
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
    public static int i(...);
}
