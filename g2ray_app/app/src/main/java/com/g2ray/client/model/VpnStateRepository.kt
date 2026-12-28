package com.g2ray.client.model

import kotlinx.coroutines.flow.MutableStateFlow

object VpnStateRepository {
    val state = MutableStateFlow(
        AppConnectionState(
            routeState = RouteState.Unknown,
            tunnelState = TunnelState.Disabled,
            message = "Disconnected",
            activeAccountId = null,
            activeProfileId = null,
            routeReady = false
        )
    )

    /** The local proxy port of the running VPN core. Null means off, or taken by another app. */
    val localProxyPort = MutableStateFlow<Int?>(null)

    /** Account of the last VPN session that ended with a verified route, and when it ended. */
    @Volatile
    var lastVerifiedSession: Pair<String, Long>? = null
}
