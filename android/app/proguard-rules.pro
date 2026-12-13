-keep class com.focusguard.app.admin.FocusDeviceAdminReceiver { *; }
-keep class com.focusguard.app.service.FocusAccessibilityService { *; }
-keep class com.focusguard.app.service.UsageMonitorService { *; }
-keep class com.focusguard.app.service.BootReceiver { *; }
-dontwarn org.json.**
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
