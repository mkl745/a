# apksig and the engine use reflection only on themselves; keep their public API intact.
-keep class com.android.apksig.** { *; }
-dontwarn com.android.apksig.**
-keep class com.mobilenative.buildengine.core.** { *; }
# javax.xml / DOM implementations are resolved by name at runtime.
-dontwarn javax.xml.**
-dontwarn org.w3c.dom.**
