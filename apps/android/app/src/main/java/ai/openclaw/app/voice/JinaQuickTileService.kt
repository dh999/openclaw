package ai.openclaw.app.voice

import ai.openclaw.app.NodeApp
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

/**
 * Quick Settings tile that toggles OpenClaw Talk mode ("지나") from the
 * system notification panel — one tap to start or mute the assistant's
 * continuous voice loop without opening the app.
 *
 * Active state = Talk mode running (mic + realtime session). Inactive
 * state = Talk off (privacy mute). State mirrors
 * [ai.openclaw.app.NodeRuntime.talkModeEnabled] so the tile reflects the
 * real runtime rather than a separate flag.
 *
 * The user must pin the tile once from the Quick Settings edit screen;
 * Android does not auto-pin third-party tiles. After pinning it lives in
 * the panel until removed.
 */
class JinaQuickTileService : TileService() {
  companion object {
    private const val TAG = "JinaQuickTile"
  }

  override fun onStartListening() {
    super.onStartListening()
    refreshTile()
  }

  override fun onClick() {
    super.onClick()
    val app = applicationContext as? NodeApp ?: return
    val runtime = app.peekRuntime()
    if (runtime == null) {
      // No active runtime yet: bring it up and start Talk.
      app.ensureRuntime().setTalkModeEnabled(true)
      Log.i(TAG, "tile click → runtime started, talk on")
    } else {
      val nowEnabled = runtime.talkModeEnabled.value
      runtime.setTalkModeEnabled(!nowEnabled)
      Log.i(TAG, "tile click → talk ${if (nowEnabled) "off" else "on"}")
    }
    refreshTile()
  }

  private fun refreshTile() {
    val app = applicationContext as? NodeApp
    val enabled = app?.peekRuntime()?.talkModeEnabled?.value == true
    val tile = qsTile ?: return
    tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
    tile.label = "지나"
    tile.subtitle = if (enabled) "듣는 중" else "꺼짐"
    runCatching {
      tile.icon = Icon.createWithResource(this, android.R.drawable.ic_btn_speak_now)
    }
    tile.updateTile()
  }
}
