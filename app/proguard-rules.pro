# ————— Reflection keeps —————
#
# F3/#86: this used to keep the whole first-party package
# (`-keep class com.holopengin.instantjpdict.** { *; }`) plus a rule for
# ai.onnxruntime, a dependency removed with the LiteRT/ORT cutover. The
# catch-all made R8's minification a no-op for the app's own code; the rules
# below are the classes that are actually reached reflectively.
#
# JNI entry points (RecNcnn/DetNcnn/KanaSizeNcnn) need no rule of their own:
# proguard-android-optimize.txt keeps every class that declares a native method
# (`-keepclasseswithmembernames,includedescriptorclasses`), which is what the
# `Java_com_holopengin_...` symbols resolve against.

# Gson: deinflect.json is mapped onto [com.holopengin.instantjpdict.util.DeinflectionRule]
# by field name (util/Deinflector.kt). Field names and the class name must survive.
-keep class com.holopengin.instantjpdict.util.DeinflectionRule { *; }

# Gson / Room: the entities and DAO payloads are mapped and instantiated by name.
-keep class com.holopengin.instantjpdict.data.** { *; }

# The OCR line payload: the JNI-adjacent result type the overlay and share
# activity pass around; kept whole so its fields stay readable to Gson/reflection
# paths without re-listing each one here.
-keep class com.holopengin.instantjpdict.LineResult { *; }

# Keep UniFFI generated classes
-keep class uniffi.nav_graph_core.** { *; }

# experiment/rune-overlay: Rune's Android host binds `dev.rune.RuneView`'s
# native methods by name (RegisterNatives) and looks up the rest of the class
# (scheduleFrame, postWake, setImeState, ...) with GetMethodID. R8 renaming any
# of those turns a working panel into a `NoSuchMethodError` inside a frame.
-keep class dev.rune.** { *; }
# The bridge's JNI exports use the standard Java_... symbol names.
-keep class com.holopengin.instantjpdict.RuneOverlayBridge { *; }
# Gson maps these to the Rust UiState by field name; R8 renaming them would
# silently produce an empty panel in release.
-keep class com.holopengin.instantjpdict.RuneUiState { *; }
-keep class com.holopengin.instantjpdict.RuneLine { *; }
-keep class com.holopengin.instantjpdict.RuneSelection { *; }
-keep class com.holopengin.instantjpdict.RuneLookup { *; }
-keep class com.holopengin.instantjpdict.RuneEntry { *; }
-keep class com.holopengin.instantjpdict.RuneReadingGroup { *; }
-keep class com.holopengin.instantjpdict.RuneAlternatives { *; }
-keep class com.holopengin.instantjpdict.RuneCandidate { *; }
-keep class com.holopengin.instantjpdict.RuneNeighbors { *; }
-keep class com.holopengin.instantjpdict.RuneNeighborLine { *; }

# experiment/rune-app: same cdylib, app-UI mode. The bridge's native methods
# are exported as Java_com_holopengin_instantjpdict_RuneAppBridge_*, so the
# class and its member names must survive R8.
-keep class com.holopengin.instantjpdict.RuneAppBridge { *; }
# Gson maps the app-mode state and its recursive node tree onto the Rust
# AppUiState/AppNode by field name (screen, title, nodes, type, ...). Renaming
# either class or its fields silently renders an empty app screen in release.
-keep class com.holopengin.instantjpdict.RuneAppUiState { *; }
-keep class com.holopengin.instantjpdict.RuneAppNode { *; }
-keep class com.holopengin.instantjpdict.RuneManualUi { *; }

# JNA Rules
-keep class com.sun.jna.** { *; }
-keepclassmembers class com.sun.jna.** {
    public *;
}

# Added to fix R8 missing classes warnings
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
