# ProGuard / R8 rules for VN Trinh Duyet TV

# Embedded Tor (tor-android + jtorctl)
-keep class org.torproject.jni.** { *; }
-keep class net.freehaven.tor.control.** { *; }

# IPtProxy (Snowflake / obfs4 pluggable transports - Go JNI bindings)
-keep class IPtProxy.** { *; }
-keep class go.** { *; }
-dontwarn IPtProxy.**
-dontwarn go.**

# AndroidX WebKit ProxyController
-keep class androidx.webkit.** { *; }
-keep class org.chromium.support_lib_boundary.** { *; }

# Media3 ExoPlayer & HLS
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Custom Views referenced in XML layouts
-keep class com.vntrinhduyet.tv.cursor.VirtualCursorView { *; }
