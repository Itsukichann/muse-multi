# ProGuard / R8 rules for Muse Multi
#
# Narrow keeps only. The previous blanket keeps for com.museai.container.**
# and androidx.webkit.** were removed: app classes are referenced directly
# (manifest entry point included), persistence uses manual org.json mapping,
# and no reflection (Class.forName / Gson / Moshi / kotlinx.serialization)
# is used, so nothing needs a package-wide keep. androidx.webkit ships its
# own consumer rules for its boundary interfaces.

# @JavascriptInterface bridge methods are invoked by name from WebView JS
# (MuseUsageBridge in MuseWebViewManager), so their names must survive R8.
-keepattributes JavascriptInterface,RuntimeVisibleAnnotations
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# WebViewClient / WebChromeClient callbacks are invoked by the framework.
-keepclassmembers class * extends android.webkit.WebViewClient {
    public <methods>;
}
-keepclassmembers class * extends android.webkit.WebChromeClient {
    public <methods>;
}
