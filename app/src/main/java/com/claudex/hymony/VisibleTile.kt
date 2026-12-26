package com.claudex.hymony

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build.VERSION.SDK_INT
import android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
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
        if (state.busy || !transfers.granted()) openApp()
        else transfers.setVisible(!state.discoverable)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        if (SDK_INT >= UPSIDE_DOWN_CAKE) startActivityAndCollapse(home(this))
        else @Suppress("DEPRECATION") startActivityAndCollapse(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }
}
