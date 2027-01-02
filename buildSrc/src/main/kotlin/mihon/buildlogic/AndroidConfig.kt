package mihon.buildlogic

import org.gradle.api.JavaVersion as GradleJavaVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget as KotlinJvmTarget

object AndroidConfig {
    // Minor API level form, mirrors mihon/main's `android-sdk-compile = "37.2"`.
    const val COMPILE_SDK = "37.2"
    // KUN -->
    // Android 17 (API 37) Local Network Protection (LNP): the in-app VPN is a userspace
    // loopback proxy whose underlay connects to the WireGuard peer; targeting 37 enforces LNP
    // on local-network peer endpoints, gated at runtime by LocalNetworkPolicy and
    // ACCESS_LOCAL_NETWORK (see VpnTunnelManager / WgTunnelRuntime).
    const val TARGET_SDK = 37
    // KUN <--
    const val MIN_SDK = 26

    // https://youtrack.jetbrains.com/issue/KT-66995/JvmTarget-and-JavaVersion-compatibility-for-easier-JVM-version-setup
    val JavaVersion = GradleJavaVersion.VERSION_17
    val JvmTarget = KotlinJvmTarget.JVM_17

    // KUN -->
    // Native toolchain for the vendored dictionary engine (:core:dictionary). Pinned so the
    // module and CI build against the same NDK/CMake (contract §1.4). CMake must be >= 3.31:
    // the vendored hoshidicts bump to 067ca9d raises its `external/glaze` to a commit that
    // requires CMake >= 3.31 (the older pin's glaze needed only 3.21).
    const val NDK_VERSION = "29.0.14206865"
    const val CMAKE_VERSION = "3.31.0"
    // KUN <--
}
