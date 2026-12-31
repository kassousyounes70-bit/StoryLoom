# StoryLoom R8 / ProGuard Obfuscation & Hardening Rules
-repackageclasses 'a'
-allowaccessmodification
-optimizationpasses 5
-renamesourcefileattribute SL
-dontusemixedcaseclassnames

# Keep JSON model classes used for styles_manifest.json / catalog parsing
-keep class com.storyloom.studio.StylePack { *; }
-keep class com.storyloom.studio.StylesManifest { *; }

# CRITICAL: Preserve WebView JavascriptInterface bridge in obfuscated Release builds
-keepattributes *Annotation*,JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.storyloom.studio.PluginWebViewRenderer$ImageBridge { *; }

# Preserve Android WebView / MediaCodec runtime hooks
-keep class android.webkit.** { *; }

# Strip debug/verbose/info logs in Release builds
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
    public static int i(...);
}
