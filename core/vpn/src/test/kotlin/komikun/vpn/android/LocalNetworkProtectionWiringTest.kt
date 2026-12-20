// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

/**
 * Source-level wiring guard for Android Local Network Protection (API 37 + targetSdk 37) in
 * `:core:vpn`: the manager gates before STARTING and maps runtime loss through the pure policy,
 * the runtime gates `.local` before the resolver and resolved literals before the attempt loop,
 * backend/awaitReady/resolver failures map through the pure runtime policy (including loopback
 * exemption and probe-failure isolation), and VpnHost shares/forwards the Android permission
 * probe.
 *
 * Behaviour of the decision matrix and every mapping branch lives in LocalNetworkPolicyTest and
 * LocalNetworkRuntimePolicyTest; VpnTunnelManagerTest covers the manager state machine. This
 * guard pins the call sites and ordering that host unit tests cannot observe without a device,
 * the userspace backend and a real resolver.
 */
class LocalNetworkProtectionWiringTest {

    private fun source(path: String): String = File("src/main/java/$path").readText()

    @Test
    fun `manager gates pre-start before STARTING and maps runtime loss through the pure policy`() {
        val manager = source("komikun/vpn/tunnel/VpnTunnelManager.kt")

        val specAt = manager.indexOf("repository.loadPreparedConfig(")
        val gateAt = manager.indexOf("LocalNetworkPolicy.endpointRequiresLocalNetwork(spec)", specAt)
        val generationAt = manager.indexOf("generation += 1", gateAt)
        val runtimeStartAt = manager.indexOf("runtime.start(spec, newGeneration)", generationAt)
        check(specAt >= 0 && gateAt > specAt) { "pre-start LNP gate must follow loadPreparedConfig" }
        check(gateAt < generationAt && generationAt < runtimeStartAt) {
            "pre-start LNP gate must precede STARTING/generation increment and runtime.start"
        }
        val gateBlock = manager.substring(gateAt, generationAt)
        gateBlock shouldContain """LocalNetworkPolicy\.isBlocked\("""
        gateBlock shouldContain """environment\.localNetworkPermissionState\(\)"""
        gateBlock shouldContain """VpnFailure\.LOCAL_NETWORK_PERMISSION_REQUIRED"""
        manager shouldContain """runtime\.requiresLocalNetwork\(generation\)"""

        val runtimeLost = functionBody(manager, "suspend fun onRuntimeLost(generation: Long)")
        val lossCallAt = runtimeLost.indexOf("LocalNetworkRuntimePolicy.runtimeLossPermissionFailure(")
        val lossRequiresAt = runtimeLost.indexOf("requiresLocalNetworkFor(generation)")
        val lossStateAt = runtimeLost.indexOf("environment.localNetworkPermissionState()")
        check(lossCallAt >= 0 && lossRequiresAt > lossCallAt && lossStateAt > lossCallAt) {
            "onRuntimeLost must map through LocalNetworkRuntimePolicy.runtimeLossPermissionFailure"
        }
        runtimeLost shouldContain """VpnFailure\.LOCAL_NETWORK_PERMISSION_REQUIRED\.name"""
        runtimeLost shouldContain """VpnFailure\.TUNNEL_ERROR\.name"""
        runtimeLost shouldContain """if\s*\(!permissionBlocked\)\s*recordUnexpectedStop\(\)"""

        val refresh = functionBody(manager, "suspend fun refreshLocalNetworkPermission()")
        refresh shouldContain """environment\.localNetworkPermissionState\(\)"""
        refresh shouldContain """LocalNetworkPolicy\.isBlocked\("""
        refresh shouldContain """retireCurrentLocked\("""
        refresh shouldContain """lastFailureCode\s*=\s*VpnFailure\.LOCAL_NETWORK_PERMISSION_REQUIRED\.name"""
        refresh shouldContain """phase\s*=\s*TunnelPhase\.IDLE"""
        refresh shouldContain """lastFailureCode\s*=\s*null"""
    }

    @Test
    fun `runtime checks dot-local before the resolver and resolved literals before the attempt loop`() {
        val runtime = source("komikun/vpn/android/WgTunnelRuntime.kt")

        val resolve = functionBody(
            runtime,
            "private suspend fun resolvePeerEndpoints(spec: PreparedTunnelSpec): PreparedTunnelSpec",
        )
        val preCheckAt = resolve.indexOf("LocalNetworkPolicy.hostRequiresPreResolutionPermission")
        val preGateAt = resolve.indexOf("LocalNetworkPolicy.isBlocked(true, localNetworkPermissionState())")
        val rewriteAt = resolve.indexOf("ConfigProcessor.rewritePeerEndpoints")
        val resolverAt = resolve.indexOf("hostResolver.resolve(host)")
        check(preCheckAt >= 0 && preCheckAt < preGateAt && preGateAt < rewriteAt && rewriteAt < resolverAt) {
            "the .local pre-resolution gate must precede rewritePeerEndpoints/hostResolver.resolve"
        }
        val recordAt = resolve.indexOf("resolverFailure.set(host to e)")
        check(recordAt > resolverAt) {
            "the resolver loop must record the failing host + cause for the pure mapping"
        }
        val mappingCalls = Regex("""resolverPermissionFailure\(failure\.first, failure\.second\)""")
            .findAll(resolve)
            .count()
        assertTrue(mappingCalls >= 2, "both resolution catch paths must call resolverPermissionFailure (found $mappingCalls)")
        check(resolve.indexOf("resolverPermissionFailure(failure.first, failure.second)") > recordAt) {
            "resolver mapping must run after the loop records the failing host"
        }
        val resolverHelper = functionRegion(
            runtime,
            "private fun resolverPermissionFailure(host: String, failure: Throwable?)",
            "private fun permissionRequiredFailure()",
        )
        resolverHelper shouldContain """LocalNetworkRuntimePolicy\.resolverPermissionFailure\("""
        resolverHelper shouldContain """permission = localNetworkPermissionState\(\)"""
        resolverHelper shouldContain """failure = failure"""

        val start = functionBody(runtime, "override suspend fun start(")
        val preResolutionGateAt = start.indexOf("permissionFailureIfBlocked(preResolutionRequired)")
        val resolveCallAt = start.indexOf("val resolvedSpec = resolvePeerEndpoints(spec)")
        val resolvedClassAt = start.indexOf("LocalNetworkPolicy.endpointRequiresLocalNetwork(resolvedSpec)")
        val resolvedGateAt = start.indexOf("permissionFailureIfBlocked(localRequired)")
        val attemptLoopAt = start.indexOf("for (attempt in 1..MAX_START_ATTEMPTS)")
        val startAttemptAt = start.indexOf("startAttempt(resolvedSpec, endpoint)")
        check(preResolutionGateAt >= 0 && preResolutionGateAt < resolveCallAt) {
            "pre-resolution local classification must gate before resolving hostnames"
        }
        check(resolveCallAt < resolvedClassAt && resolvedClassAt < resolvedGateAt) {
            "resolved peer literals must be classified and gated after resolution"
        }
        check(resolvedGateAt < attemptLoopAt && attemptLoopAt < startAttemptAt) {
            "post-resolution local classification must precede the attempt loop/backend start"
        }
        check(startAttemptAt < start.indexOf("TunnelReadinessPolicy.isReady(", startAttemptAt)) {
            "startAttempt must precede the post-probe readiness checks"
        }
    }

    @Test
    fun `runtime maps backend and awaitReady failures through the pure policy before retry and generic errors`() {
        val runtime = source("komikun/vpn/android/WgTunnelRuntime.kt")

        val startAttempt = functionBody(runtime, "private suspend fun startAttempt(")
        val retryCheckAt = startAttempt.indexOf("LocalNetworkRuntimePolicy.isRetryableStartFailure(failure)")
        val mappingBeforeRetry = startAttempt.indexOf("backendPermissionFailureIfBlocked(localRequired)", retryCheckAt)
        val retryThrowAt = startAttempt.indexOf("throw RetryableAttemptFailure(AttemptKind.PORT, failure)", retryCheckAt)
        check(retryCheckAt >= 0 && mappingBeforeRetry in retryCheckAt until retryThrowAt) {
            "backend permission mapping must run before isRetryableStartFailure retry mapping"
        }
        val startCatchAt = startAttempt.indexOf("catch (e: Throwable)")
        val startCatchMapAt = startAttempt.indexOf("backendPermissionFailureIfBlocked(localRequired)", startCatchAt)
        val startCatchGenericAt = startAttempt.indexOf(
            "VpnFailure.TUNNEL_ERROR, \"Tunnel engine start failed\"",
            startCatchAt,
        )
        check(startCatchAt >= 0 && startCatchMapAt > startCatchAt && startCatchMapAt < startCatchGenericAt) {
            "backend.start exceptions must map to the permission failure before the generic TUNNEL_ERROR"
        }
        val backendHelper = functionRegion(
            runtime,
            "private fun backendPermissionFailureIfBlocked(localRequired: Boolean)",
            "private fun awaitReadyPermissionFailureIfBlocked(localRequired: Boolean)",
        )
        backendHelper shouldContain """LocalNetworkRuntimePolicy\.backendStartPermissionFailure\("""
        backendHelper shouldContain """requiresLocalNetwork = localRequired"""
        backendHelper shouldContain """permission = localNetworkPermissionState\(\)"""

        val awaitWrapper = functionBody(runtime, "private suspend fun awaitReadyWithPermission(localRequired: Boolean)")
        val awaitCallAt = awaitWrapper.indexOf("awaitReady()")
        val awaitMappingAt = awaitWrapper.indexOf("awaitReadyPermissionFailureIfBlocked(localRequired)")
        val awaitRethrowAt = awaitWrapper.indexOf("throw e", awaitMappingAt)
        check(awaitCallAt >= 0 && awaitMappingAt > awaitCallAt && awaitMappingAt < awaitRethrowAt) {
            "awaitReadyWithPermission must map the failure before rethrowing the original error"
        }
        val awaitHelper = functionRegion(
            runtime,
            "private fun awaitReadyPermissionFailureIfBlocked(localRequired: Boolean)",
            "private fun buildTunnel(",
        )
        awaitHelper shouldContain """LocalNetworkRuntimePolicy\.awaitReadyPermissionFailure\("""
        awaitHelper shouldContain """requiresLocalNetwork = localRequired"""
        awaitHelper shouldContain """permission = localNetworkPermissionState\(\)"""
        val rawAwaitReadyCalls = Regex("""(?<!WithPermission)(?<!fun )awaitReady\(\)""").findAll(runtime).count()
        assertEquals(
            1,
            rawAwaitReadyCalls,
            "only awaitReadyWithPermission may call awaitReady() directly (found $rawAwaitReadyCalls)",
        )

        // Attempt-loop mapping uses the pure helper with the probe guard, and an already-typed
        // permission failure is rethrown unchanged.
        runtime shouldContain """LocalNetworkRuntimePolicy\.attemptFailurePermissionRequired\("""
        runtime shouldContain """probeFailure = e\.kind == AttemptKind\.PROBE"""
        runtime shouldContain """probeFailure = e\.failure == VpnFailure\.PROXY_PROBE_FAILED"""
        runtime shouldContain """probeFailure = lastKind == AttemptKind\.PROBE"""
        assertTrue(
            runtime.contains("if (e.failure == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED) throw e"),
            "an already-typed permission failure must be rethrown unchanged",
        )

        // Loopback probe failures keep their existing error path: awaitProbe must not map LNP.
        val awaitProbe = functionBody(runtime, "private suspend fun awaitProbe(endpoint: ProxyEndpoint)")
        awaitProbe shouldNotContain """LocalNetworkPolicy|LocalNetworkRuntimePolicy|permissionRequiredFailure|Permission"""
    }

    @Test
    fun `loopback exemption is checked first and loopback proxy relay probe stay LNP-free`() {
        val runtimePolicy = source("komikun/vpn/policy/LocalNetworkRuntimePolicy.kt")
        val resolverMapping = functionBody(runtimePolicy, "fun resolverPermissionFailure(")
        val loopbackAt = resolverMapping.indexOf("LocalNetworkPolicy.isLoopbackHost(host)")
        val blockedAt = resolverMapping.indexOf("LocalNetworkPolicy.isBlocked(")
        val failureAt = resolverMapping.indexOf("isPermissionLike(failure)")
        check(loopbackAt >= 0 && loopbackAt < blockedAt && blockedAt < failureAt) {
            "resolver mapping must exempt loopback before the blocked/permission-like checks"
        }

        val policy = source("komikun/vpn/policy/LocalNetworkPolicy.kt")
        policy shouldContain """LocalNetworkHostKind\.LOOPBACK"""
        policy shouldContain """fun\s+isLoopbackHost\(host:\s*String\)"""
        for (path in listOf(
            "komikun/vpn/relay/LoopbackHttpRelay.kt",
            "komikun/vpn/android/AndroidWebViewProxyDriver.kt",
            "komikun/vpn/tunnel/ProxyEndpointStore.kt",
            "komikun/vpn/tunnel/HttpProxyProbe.kt",
        )) {
            source(path) shouldNotContain """LocalNetwork|ACCESS_LOCAL_NETWORK"""
        }
    }

    @Test
    fun `host shares the Android permission probe with the runtime and forwards refresh`() {
        val host = source("komikun/vpn/android/VpnHost.kt")
        val ctorStart = host.indexOf("WgTunnelRuntime(")
        val ctorEnd = host.indexOf("val managerInstance = VpnTunnelManager(", ctorStart)
        check(ctorStart >= 0 && ctorEnd > ctorStart) {
            "missing WgTunnelRuntime construction in VpnHost"
        }
        val runtimeCtor = host.substring(ctorStart, ctorEnd)
        runtimeCtor shouldContain
            """localNetworkPermissionState\s*=\s*\{\s*environment\.localNetworkPermissionState\(\)\s*\}"""
        host shouldContain
            """fun\s+localNetworkPermissionState\(\):\s*LocalNetworkPermissionState\s*=\s*environment\.localNetworkPermissionState\(\)"""
        val refresh = functionBody(host, "suspend fun refreshLocalNetworkPermission()")
        refresh shouldContain """manager\.refreshLocalNetworkPermission\(\)"""

        val environment = source("komikun/vpn/android/AndroidVpnEnvironment.kt")
        environment shouldContain
            """override\s+fun\s+localNetworkPermissionState\(\):\s*LocalNetworkPermissionState\s*=\s*localNetworkPermission\.state\(\)"""

        val permission = source("komikun/vpn/android/AndroidLocalNetworkPermission.kt")
        permission shouldContain """Manifest\.permission\.ACCESS_LOCAL_NETWORK"""
        permission shouldContain """ContextCompat\.checkSelfPermission\("""
        permission shouldContain """Build\.VERSION\.SDK_INT"""
        permission shouldContain """context\.applicationInfo\.targetSdkVersion"""
        permission shouldContain """LocalNetworkPolicy\.isEnforced\(platformSdk,\s*targetSdk\)"""
        permission shouldContain """runCatching\s*\{"""
        permission shouldContain """getOrDefault\(false\)"""
        permission shouldNotContain
            """ActivityResultContracts|rememberLauncherForActivityResult|requestPermissions\("""
    }

    private fun functionRegion(source: String, signature: String, nextSignature: String): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "missing declaration: $signature" }
        val end = source.indexOf(nextSignature, start + signature.length)
        check(end > start) { "missing declaration after $signature: $nextSignature" }
        return source.substring(start, end)
    }

    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "missing declaration: $signature" }
        val open = source.indexOf('{', start)
        check(open > start) { "no block for: $signature" }
        return balancedBlock(source, open)
    }

    private fun balancedBlock(source: String, open: Int): String {
        val close = matchingDelimiter(source, open, '{', '}')
        return source.substring(open, close + 1)
    }

    private fun matchingDelimiter(source: String, open: Int, openChar: Char, closeChar: Char): Int {
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        error("unterminated $openChar starting at $open")
    }

    private infix fun String.shouldContain(pattern: String) {
        if (!Regex(pattern).containsMatchIn(this)) {
            fail("expected the source to contain /$pattern/")
        }
    }

    private infix fun String.shouldNotContain(pattern: String) {
        if (Regex(pattern).containsMatchIn(this)) {
            fail("expected the source not to match /$pattern/")
        }
    }
}
