package com.claudex.hymony

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.*

/** Quick settings switch for being discoverable by nearby devices. */
class VisibleTile : TileService() {
    private val transfers get() = (application as Hymony).transfers
    private var watching: Job? = null

    /** The saved choice outlives the process, so it only counts while the service is really running. */
    private val TransferState.discoverable get() = visible && serving

    override fun onStartListening() {
        watching = CoroutineScope(Dispatchers.Main).launch { transfers.state.collect(::show) }
    }

    override fun onStopListening() {
        watching?.cancel()
    }

    private fun show(state: TransferState) {
        val tile = qsTile ?: return
        tile.state = if (state.discoverable) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = when {
            state.busy -> "正在传输"
            !state.discoverable -> "已关闭"
            state.blocker == Blocker.BLUETOOTH -> "蓝牙已关闭"
            state.blocker == Blocker.WIFI -> "WLAN 已关闭"
            state.audience == Audience.SHARED -> "分享过的设备"
            else -> state.closing(this)?.let { "所有人，$it 止" } ?: "所有人"
        }
        tile.updateTile()
    }

    override fun onClick() {
        val state = transfers.state.value
        if (state.busy || !transfers.granted()) startActivityAndCollapse(home(this))
        else transfers.setVisible(!state.discoverable)
    }
}
