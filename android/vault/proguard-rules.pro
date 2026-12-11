# JNA is driven by reflection and from native code, and its AAR ships no rules
# of its own: the generated bindings (uniffi.vulti_ffi) and tailcat's library
# interface (engine/Tailcat.kt) are found by name.
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.Structure { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keep class * extends com.sun.jna.IntegerType { <init>(...); }
-keep class * extends com.sun.jna.PointerType { <init>(...); }
-dontwarn java.awt.**
-keep class uniffi.vulti_ffi.** { *; }
# libvulti_net finds this one by its name (engine/Iroh.kt).
-keep class com.vulti.engine.IrohJni { *; }
