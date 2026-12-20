// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.wgtunnel.backend.AndroidApplicationProvider
import com.wgtunnel.backend.state.BackendStatus
import komikun.vpn.R
import komikun.vpn.tunnel.VpnTunnelState
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WG Tunnel [AndroidApplicationProvider] for the userspace proxy tunnel.
 *
 * The app itself declares no system VPN service and requests no VPN slot or consent: the
 * proxy mode owns its own listeners, while WG Tunnel's `TunnelService` remains the only
 * special-use foreground service (the app manifest removes the AAR's `VpnService` and
 * `VpnCompanionService`). The ids exist to satisfy the interface, and the persistent
 * notification is what the user sees while the tunnel is up. Both ids are stable,
 * non-colliding constants below the app's other ids.
 *
 * Every user-visible string comes from [VpnNotificationStrings] — this module never reads an
 * i18n module directly and never passes a raw failure message through to the notification.
 */
class WgApplicationProvider(
    appContext: Context,
    private val notificationStrings: VpnNotificationStrings,
    private val tunnelId: Int,
    /** Current tunnel state, read when the persistent notification is built. */
    private val stateProvider: () -> VpnTunnelState,
) : AndroidApplicationProvider {

    // The ctor parameter cannot be named `context`: it would clash with the interface's own
    // `context` member (and the compiler reads the initializer as the hidden supertype member).
    override val context: Context = appContext
    override val vpnNotificationId: Int = VPN_NOTIFICATION_ID
    override val proxyNotificationId: Int = PROXY_NOTIFICATION_ID

    private val channelCreated = AtomicBoolean(false)

    /** Emitted whenever the tunnel state changes so the library refreshes the notification. */
    private val _persistentNotificationSignals = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val persistentNotificationSignals: Flow<Unit> =
        _persistentNotificationSignals.asSharedFlow()

    fun emitSignal() {
        _persistentNotificationSignals.tryEmit(Unit)
    }

    private fun ensureChannel() {
        if (channelCreated.compareAndSet(false, true)) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                notificationStrings.channelName,
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = notificationStrings.channelDescription
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    /**
     * The identity the library compares to decide whether the persistent notification must be
     * rebuilt: the engine's transport state plus everything user-visible (phase, profile,
     * failure code). Secrets never enter the key — a profile name/id and a failure code carry
     * no material.
     */
    override fun persistentNotificationKey(status: BackendStatus): Any {
        val state = stateProvider()
        return buildString {
            append("transport=").append(status.activeTunnels[tunnelId]?.transportState)
            append(";phase=").append(state.phase)
            append(";profile=").append(state.profileName.orEmpty())
            append(";failure=").append(state.lastFailureCode.orEmpty())
        }
    }

    override fun refreshStatusUi() {
        emitSignal()
    }

    override val vpnInitNotification: Notification
        get() {
            ensureChannel()
            return baseBuilder().build()
        }

    override val proxyInitNotification: Notification
        get() {
            ensureChannel()
            return baseBuilder().build()
        }

    /**
     * Only ever consumed by the library's TUN/VpnService path, which this module never uses
     * (userspace proxy only — no `VpnService`, no configure callback). The interface demands a
     * non-null value, so a PendingIntent for a no-op action that no component handles is
     * returned; if this ever fires, nothing happens.
     */
    override fun createVpnConfigurePendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            CONFIGURE_NOOP_REQUEST_CODE,
            Intent(context, VpnActionReceiver::class.java).apply {
                action = ACTION_CONFIGURE_NOOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    override suspend fun buildVpnPersistentNotification(status: BackendStatus): Notification =
        buildNotification()

    override suspend fun buildProxyPersistentNotification(status: BackendStatus): Notification =
        buildNotification()

    private fun buildNotification(): Notification {
        ensureChannel()
        val state = stateProvider()
        // The raw failure message never reaches the notification: failures are shown by the
        // static ERROR copy, while details stay in the tunnel state for the settings surface.
        val text = notificationStrings.text(
            phase = state.phase,
            profileName = state.profileName,
            failureMessage = null,
        )
        return baseBuilder()
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .addAction(disconnectAction())
            .build()
    }

    private fun baseBuilder(): NotificationCompat.Builder =
        NotificationCompat.Builder(this.context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentTitle(notificationStrings.title(stateProvider().phase))

    private fun disconnectAction(): NotificationCompat.Action {
        val intent = Intent(context, VpnActionReceiver::class.java).apply {
            action = VpnActionReceiver.ACTION_DISCONNECT
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pending = PendingIntent.getBroadcast(context, DISCONNECT_REQUEST_CODE, intent, flags)
        return NotificationCompat.Action.Builder(
            R.drawable.ic_vpn_notification,
            notificationStrings.disconnectAction,
            pending,
        ).build()
    }

    companion object {
        const val CHANNEL_ID: String = "komikun_vpn"
        const val VPN_NOTIFICATION_ID: Int = 0x5610
        const val PROXY_NOTIFICATION_ID: Int = 0x5611

        /** Action for the never-fired configure PendingIntent; no component handles it. */
        const val ACTION_CONFIGURE_NOOP: String = "komikun.vpn.action.CONFIGURE_NOOP"

        private const val DISCONNECT_REQUEST_CODE: Int = 0x5612
        private const val CONFIGURE_NOOP_REQUEST_CODE: Int = 0x5613
    }
}
