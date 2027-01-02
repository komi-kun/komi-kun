// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import android.content.Context
import eu.kanade.domain.connections.service.ConnectionsPreferences
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.backup.create.filterAppPreferencesBySections
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.data.sync.SettingsItems
import eu.kanade.tachiyomi.data.sync.withEnabledSectionPreferences
import io.mockk.mockk
import komikun.network.KunRouteTarget
import komikun.vpn.prefs.SourceVpnMode
import komikun.vpn.prefs.SourceWebRtcMitigation
import komikun.vpn.prefs.VpnPreferences
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.service.CategoryIdPreferences
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.history.service.HistoryPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.upcoming.service.UpcomingPreferences
import tachiyomi.domain.updates.service.UpdatesPreferences

/**
 * The in-app VPN state must never leave the device: tunnel state is device-local and the profile
 * blobs contain encrypted keys, so the whole `pref_vpn_` prefix is dropped when a backup is
 * created and dropped again on every restore path — including an older or hand-edited payload
 * that still carries the keys. These tests drive the real [PreferenceBackupCreator] and
 * [PreferenceRestorer] over the real [VpnPreferences], so a new VPN key that escapes the prefix
 * (or a filter that stops covering it) fails here.
 */
class VpnBackupExclusionTest {

    private val controlKey = "sync_library_entries"

    /** Seeds the real VPN preferences with a representative set of the feature's own keys. */
    private fun seededVpnStore(): Pair<InMemoryPreferenceStore, VpnPreferences> {
        val store = InMemoryPreferenceStore()
        val vpn = VpnPreferences(store)
        vpn.setEnabled(true)
        vpn.activeProfileId.set("profile-1")
        vpn.setSourceMode(12L, SourceVpnMode.USE_VPN)
        vpn.setWebRtcMitigation(false)
        vpn.setSourceWebRtcMitigation(12L, SourceWebRtcMitigation.DISABLED)
        vpn.setTargetTunnelEnabled(KunRouteTarget.DISCORD_RPC, false)
        return store to vpn
    }

    /**
     * The real [InMemoryPreferenceStore] exposes its [Preference] wrappers from `getAll()`, while
     * the Android store exposes raw values; unwrap them so the creator sees the same values it
     * does in production.
     */
    private fun rawStore(store: PreferenceStore): PreferenceStore =
        object : PreferenceStore by store {
            override fun getAll(): Map<String, *> = store.getAll().mapValues { (_, value) ->
                if (value is Preference<*>) value.get() else value
            }
        }

    private fun restorer(store: PreferenceStore): PreferenceRestorer {
        val categoryStore = InMemoryPreferenceStore()
        return PreferenceRestorer(
            context = mockk<Context>(relaxed = true),
            getCategories = mockk(),
            categoryIdPreferences = CategoryIdPreferences(
                libraryPreferences = LibraryPreferences(categoryStore),
                downloadPreferences = DownloadPreferences(categoryStore),
                historyPreferences = HistoryPreferences(categoryStore),
                updatesPreferences = UpdatesPreferences(categoryStore),
                upcomingPreferences = UpcomingPreferences(categoryStore),
                connectionsPreferences = ConnectionsPreferences(categoryStore),
            ),
            preferenceStore = store,
        )
    }

    @Test
    fun `vpn preferences never leave the device in an app backup`() {
        val (store, vpn) = seededVpnStore()
        store.getBoolean(controlKey, false).set(true)
        // Sanity: the seed wrote real values under the prefix, including the new WebRTC keys.
        assertTrue(vpn.isEnabled())
        val seededKeys = rawStore(store).getAll().keys
        assertTrue("pref_vpn_webview_webrtc_mitigation" in seededKeys) {
            "the global WebRTC mitigation key was not seeded"
        }
        assertTrue(VpnPreferences.sourceWebRtcMitigationKey(12L) in seededKeys) {
            "the per-source WebRTC mitigation key was not seeded"
        }

        val creator = PreferenceBackupCreator(mockk<SourceManager>(relaxed = true), rawStore(store))

        val keys = creator.createApp(includePrivatePreferences = true).map { it.key }

        // Only the control key survives: every seeded `pref_vpn_` key is dropped.
        assertEquals(listOf(controlKey), keys)
    }

    @Test
    fun `vpn preferences are never restored, not even from a hand-edited payload`() = runTest {
        val (store, vpn) = seededVpnStore()
        store.getBoolean(controlKey, false).set(true)

        restorer(store).restorePreferences(
            listOf(
                BackupPreference("${VpnPreferences.KEY_PREFIX}enabled", BooleanPreferenceValue(false)),
                BackupPreference(
                    VpnPreferences.sourceModeKey(12L),
                    StringPreferenceValue(SourceVpnMode.DIRECT.name),
                ),
                BackupPreference(
                    "pref_vpn_webview_webrtc_mitigation",
                    BooleanPreferenceValue(true),
                ),
                BackupPreference(
                    VpnPreferences.sourceWebRtcMitigationKey(12L),
                    StringPreferenceValue(SourceWebRtcMitigation.ENABLED.name),
                ),
                BackupPreference(controlKey, BooleanPreferenceValue(true)),
            ),
            store,
            backupCategories = null,
            options = RestoreOptions(),
            isAppPreferences = true,
        )

        // The local values survived the incoming overrides; the control key restored normally.
        assertTrue(vpn.isEnabled())
        assertEquals(SourceVpnMode.USE_VPN, vpn.sourceMode(12L))
        assertFalse(vpn.isWebRtcMitigationEnabled())
        assertEquals(SourceWebRtcMitigation.DISABLED, vpn.sourceWebRtcMitigation(12L))
        assertTrue(store.getBoolean(controlKey, false).get())
    }

    @Test
    fun `vpn keys are dropped by the shared sync preference filter and section merge helper`() {
        val vpnKey = "${VpnPreferences.KEY_PREFIX}enabled"
        val sourceModeKey = VpnPreferences.sourceModeKey(12L)
        val webRtcKey = "pref_vpn_webview_webrtc_mitigation"
        val sourceWebRtcKey = VpnPreferences.sourceWebRtcMitigationKey(12L)
        val targetKey = "${VpnPreferences.KEY_PREFIX}target_discord_rpc"
        val prefs = listOf(
            BackupPreference(vpnKey, BooleanPreferenceValue(true)),
            BackupPreference(sourceModeKey, StringPreferenceValue(SourceVpnMode.DIRECT.name)),
            BackupPreference(webRtcKey, BooleanPreferenceValue(false)),
            BackupPreference(sourceWebRtcKey, StringPreferenceValue(SourceWebRtcMitigation.ENABLED.name)),
            BackupPreference(targetKey, BooleanPreferenceValue(true)),
            BackupPreference(controlKey, BooleanPreferenceValue(true)),
        )

        val cases = listOf(
            Triple(true, true, listOf(controlKey)),
            Triple(true, false, listOf(controlKey)),
            Triple(false, true, emptyList()),
        )
        for ((appSettings, sourceSettings, expected) in cases) {
            assertEquals(
                expected,
                filterAppPreferencesBySections(prefs, appSettings, sourceSettings).map { it.key },
                "vpn keys must be dropped with app=$appSettings source=$sourceSettings",
            )
        }
        assertEquals(
            listOf(controlKey),
            SettingsItems(preferences = prefs)
                .withEnabledSectionPreferences(appSettings = true, sourceSettings = true)
                .preferences
                .map { it.key },
        )
    }

    @Test
    fun `vpn keys are dropped from source-settings restores too`() = runTest {
        // The skip in restorePreferences is unconditional: no source store legitimately holds a
        // `pref_vpn_` key, so a payload smuggled through the source-settings section is dropped
        // the same way.
        val (store, vpn) = seededVpnStore()

        restorer(store).restorePreferences(
            listOf(
                BackupPreference("${VpnPreferences.KEY_PREFIX}enabled", BooleanPreferenceValue(false)),
                BackupPreference(
                    "pref_vpn_webview_webrtc_mitigation",
                    BooleanPreferenceValue(true),
                ),
            ),
            store,
            backupCategories = null,
            options = RestoreOptions(),
            isAppPreferences = false,
        )

        assertTrue(vpn.isEnabled())
        assertFalse(vpn.isWebRtcMitigationEnabled())
    }
}
