// SPDX-License-Identifier: Apache-2.0
// KUN -->
// :core:vpn — in-app VPN foundation (Apache-2.0).
// Pure-Kotlin logic for an app-local, userspace WireGuard *proxy* tunnel (loopback HTTP proxies
// over a WireGuard engine — no OS-level VPN slot of any kind) lives under komikun.vpn.*.
// The WireGuard protocol stack itself comes from WG Tunnel (MIT): the config
// parser plus the backend/JNI Android backend artifacts, resolved as plain Maven dependencies
// (no vendored code, no native fetch task, no checksum manifest).
// Hard rule: no dependency on :core:ocr or :core:dictionary.
// KUN <--

plugins {
    id("mihon.library")
    kotlin("plugin.serialization")
}

android {
    namespace = "komikun.vpn"

    // KUN -->
    // Keep rules for the WG Tunnel reflection/JNI/serialization surface and our stored/state
    // models, applied to consumers (the app's minified nightly/release builds).
    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }
    // KUN <--
}

dependencies {
    implementation(projects.core.common)

    // WG Tunnel (MIT): `parser` is the authoritative wg-quick/Amnezia config model; `backend`
    // is the KMP userspace backend and `backend-android-jni` its Android JNI implementation.
    implementation(libs.wgtunnel.parser)
    implementation(libs.wgtunnel.backend)
    implementation(libs.wgtunnel.backend.android.jni)

    // NotificationCompat for the persistent notification, androidx.webkit for the WebView
    // PROXY_OVERRIDE proxy (both Apache-2.0; no GPL surface).
    implementation(androidx.corektx)
    implementation(libs.androidx.webkit)

    testImplementation(libs.bundles.test)
    testImplementation(kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
