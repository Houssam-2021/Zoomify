# R8 rules for MegaCam. Turned on in MegaCam Lab first; the Play build follows once Lab has been tested.

# Readable crash reports: keep file names and line numbers (the mapping file turns names back).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Saved settings store enum constants by name (SettingsStore: mode.name / enumValues().firstOrNull { it.name == ... }).
# Renamed constants would make every update reset the user's settings.
-keepclassmembernames enum com.zoomify.camera.** { <fields>; }

# Lab, AI Zoom Enhance: TensorFlow Lite's native code calls back into these Java classes by name.
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
