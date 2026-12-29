# gomobile-generated JNI facade (com.sharedpool.dnstt.mobile.Core / Protector),
# the go.Seq runtime and any proxy classes. JNI looks these up by name at
# runtime, so keep the whole generated tree.
-keep class go.** { *; }
-keep class com.sharedpool.dnstt.** { *; }
-keep interface com.sharedpool.dnstt.** { *; }

# hev-socks5-tunnel registers its natives against this exact class in JNI_OnLoad.
-keep class hev.htproxy.TProxyService { *; }

# badvpn udpgw codec diagnostics bridge.
-keep class com.sharedpool.dnstt.core.UdpgwNative { *; }

# Keep annotations and generic signatures used by org.json-style reflection and
# Kotlin coroutines.
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn golang.org.**
