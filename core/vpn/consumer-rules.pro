# SPDX-License-Identifier: Apache-2.0
# Keep rules for :core:vpn (in-app VPN foundation, Apache-2.0).
#
# WG Tunnel 1.14.9 (MIT) ships consumer rules for its native/JNI bridge, but its
# kotlinx.serialization models (`com.wgtunnel.parser.*`, `com.wgtunnel.backend.model.**`) are not
# covered by the app-wide serializer keeps, and the backend resolves bridge/callback classes from
# native code by name. Keep the whole dependency surface so a minified nightly cannot strip a
# serializer or a JNI callback the native libraries call by name.

# WG Tunnel parser + backend (config models, generated serializers and companions).
-keep,allowoptimization class com.wgtunnel.** { *; }
-keep,includedescriptorclasses class com.wgtunnel.**$$serializer { *; }
-keepclassmembers class com.wgtunnel.** {
    *** Companion;
}
-keepclasseswithmembers class com.wgtunnel.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Native/JNI surface (defence in depth: the AAR consumer rules also keep these).
-keepclasseswithmembernames class com.wgtunnel.** {
    native <methods>;
}
-keep class com.wgtunnel.backend.TunnelStatusCallback { *; }
-keep class * implements com.wgtunnel.backend.TunnelStatusCallback { *; }
-keep class com.wgtunnel.backend.SocketProtector { *; }
-keep class * implements com.wgtunnel.backend.SocketProtector { *; }
-keep class com.wgtunnel.backend.StrictSplitBridge { *; }
-keep class com.wgtunnel.backend.dns.NativeDnsResolver { *; }
-keep class com.wgtunnel.backend.dns.UnderlayDnsBridge { *; }
-keep class com.wgtunnel.hevtunnel.TProxyService { *; }

# komi-kun VPN models and policy/value types: profile metadata is persisted as JSON and the
# tunnel phase/failure/state types cross the manager/UI boundary. Keep their names/members and
# the generated serializers so a minified build keeps the same wire/state representation.
-keep,allowoptimization class komikun.vpn.profile.VpnProfileMetadata { *; }
-keep,includedescriptorclasses class komikun.vpn.**$$serializer { *; }
-keepclassmembers class komikun.vpn.** {
    *** Companion;
}
-keepclasseswithmembers class komikun.vpn.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,allowoptimization class komikun.vpn.model.** { *; }
-keep,allowoptimization class komikun.vpn.policy.** { *; }
-keep,allowoptimization class komikun.vpn.prefs.VpnPreferences { *; }
-keep,allowoptimization class komikun.vpn.tunnel.VpnTunnelState { *; }
-keep,allowoptimization class komikun.vpn.tunnel.TunnelPhase { *; }

# Routing entry point: the client-generation seam. Kept by name so a minified build cannot
# inline the whole object away (verify-vpn-r8.sh requires the class to stay defined in dex).
-keep class komikun.vpn.routing.KunRoutedClientFactory { *; }

# Keep annotations/Signature for the serialization reflective machinery.
-keepattributes Signature,*Annotation*,InnerClasses
