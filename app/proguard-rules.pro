-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn com.tom_roush.**
# Glance finds the placed widgets by their class names, which must stay the same between app versions.
-keepnames class jp.n624.takupoke.android.widget.*Widget
