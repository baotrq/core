package com.maxrave.data.mediaservice.ios

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.Network.nw_path_get_status
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.darwin.dispatch_queue_create

/**
 * Whether the device has a usable network path, for the player: a failure while offline is the network's,
 * not the stream's, so it must not use up the reload tries. Starts as online and stays alive for the process,
 * like the player itself. "Satisfied" only says a route exists: a weak cellular signal still counts as online.
 */
internal object IosNetworkMonitor {
    private val state = MutableStateFlow(true)
    val online: StateFlow<Boolean> = state.asStateFlow()

    // Held so the monitor is not released while the process runs.
    private val monitor =
        nw_path_monitor_create().also { monitor ->
            nw_path_monitor_set_update_handler(monitor) { path ->
                state.value = nw_path_get_status(path) == nw_path_status_satisfied
            }
            nw_path_monitor_set_queue(monitor, dispatch_queue_create("com.baotrq.simpmusic.player-network", null))
            nw_path_monitor_start(monitor)
        }

    val isOnline: Boolean get() = online.value
}
